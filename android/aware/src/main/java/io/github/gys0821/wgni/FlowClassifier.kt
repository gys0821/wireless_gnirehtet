package io.github.gys0821.wgni

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

// Pin the available epochs before lookup. The owner of a socket tuple
// can change while a datagram or a data-bearing SYN waits in the queue.
internal class FlowClassifier(
    private val receiver: ReceiverRoutes,
    private val routes: RouteTable,
    private val write: (ByteArray, RouteRef, () -> Boolean) -> Boolean,
    private val failed: (Fault, Exception) -> Unit,
    private val nanoTime: () -> Long = receiver.nanoTime
) : Closeable {
    private class Pending(
        val key: FlowKey, val data: ByteArray, val ready: Map<String, RouteRef>,
        val start: Long, val owner: Int?, val depth: Int
    ) {
        val enqueued = System.nanoTime()
        var cancelled = false
    }
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "WGNI app packets") }
    private val queues = HashMap<FlowKey, ArrayDeque<Pending>>()
    private val turns = ArrayDeque<Pending>()
    private var draining = false
    // Each direction normally has one reader. Racing readers can replace an
    // immutable address pair, but always use the pair for their own key.
    @Volatile private var outgoing: FlowKey.Endpoints? = null
    @Volatile private var incoming: FlowKey.Endpoints? = null
    private val flows = routes.flows
    private var packets = 0
    private var bytes = 0
    @Volatile private var closed = false
    private val drops = AtomicLong()
    private val unknown = AtomicLong()
    val discarded get() = drops.get()
    val unresolved get() = unknown.get()

    fun submit(packet: ByteArray, size: Int) {
        if (closed) return
        if (!receiver.policy.usable) {
            routes.metrics.toPeer(null).rejected()
            drops.incrementAndGet()
            return
        }
        val start = nanoTime()
        val key = FlowKey.parse(packet, size)
        if (key == null) {
            routes.metrics.toPeer(null).rejected()
            drops.incrementAndGet()
            return
        }
        val ready = routes.readyRoutes(key.protocol)
        // Do the lookup on the TUN reader outside all locks. Only another
        // packet from the kernel may retry an unresolved connection.
        val udp = key.protocol == 17
        val owner = if (udp || (key.opens(packet) && needsSynOwner(key, packet))) {
            val last = outgoing
            val addresses = if (last?.key == key) last else FlowKey.Endpoints(key).also { outgoing = it }
            val before = System.nanoTime()
            val uid = try { addresses.owner(receiver.owner) } catch (e: Exception) {
                stop(Fault.VPN_READ, e)
                return
            }
            val elapsed = System.nanoTime() - before
            val metrics = routes.metrics.toPeer(if (uid < 0) null else ready[receiver.policy.keyFor(uid)])
            metrics.lookup(elapsed)
            if (uid < 0 || (udp && !flows.checkUdpOwner(key, uid))) {
                metrics.rejected()
                if (uid < 0) unknown.incrementAndGet()
                drops.incrementAndGet()
                return
            }
            uid
        } else null
        enqueue(key, packet, size, ready, start, owner)
    }

    // Retire an earlier connection before the lookup, even if this SYN
    // has no owner, is blocked, expires or cannot be queued.
    @Synchronized private fun needsSynOwner(key: FlowKey, packet: ByteArray): Boolean {
        val seq = key.tcpSequence(packet)
        val queue = queues[key]
        if (queue?.any { !it.cancelled && key.opens(it.data) && key.tcpSequence(it.data) != seq } == true) {
            queue.forEach { it.cancelled = true }
        }
        val previous = flows.current(key) ?: return true
        if (previous.initialSeq == seq) return false
        flows.remove(key, previous)
        return true
    }

    @Synchronized private fun enqueue(
        key: FlowKey, packet: ByteArray, size: Int,
        ready: Map<String, RouteRef>, start: Long, owner: Int?
    ) {
        if (closed) return
        val queue = queues[key]
        if (packets >= 256 || bytes + size > 512 * 1024 || (queue?.size ?: 0) >= 8) {
            val binding = flows.current(key)
            val routeKey = owner?.let(receiver.policy::keyFor)
            val ref = if (routeKey == null) binding?.ref else ready[routeKey]
            val meter = routes.metrics.toPeer(ref)
            meter.queued(queue?.size ?: 0)
            meter.overflow()
            drops.incrementAndGet()
            // Under congestion keep an established UDP run only if the full
            // queue, current grant and fresh lookup still agree. Every item
            // must also pass the usual epoch, binding and deadline checks.
            if (key.protocol == 17 && owner != null && routeKey != null && ref != null &&
                binding?.uid == owner && binding.ref == ref && receiver.policy.usable &&
                routes.permits(ref, 17) && queue != null &&
                queue.all { !it.cancelled && it.owner == owner && it.ready[routeKey] == ref }) return
            // Established TCP can retransmit the excess packet. Keep both
            // its binding and the packets already admitted in this run.
            if (key.protocol == 6 && !key.resets(packet) && binding != null) return
            queue?.forEach { it.cancelled = true }
            forgetTcp(key)
            return
        }
        val entry = Pending(key, packet.copyOf(size), ready, start, owner, (queue?.size ?: 0) + 1)
        packets++
        bytes += size
        if (queue == null) {
            queues[key] = ArrayDeque<Pending>(1).apply { addLast(entry) }
            turns.addLast(entry)
            if (!draining) {
                draining = true
                writer.execute(drain)
            }
        } else queue.addLast(entry)
    }

    private fun forgetTcp(key: FlowKey) {
        if (key.protocol == 6) flows.current(key)?.let { flows.remove(key, it) }
    }

    @Synchronized private fun live(item: Pending) =
        !closed && !item.cancelled && nanoTime() - item.start < 100_000_000L

    @Synchronized private fun advance(item: Pending, metrics: PacketMetrics, sent: Boolean) {
        val key = item.key
        val queue = queues[key] ?: return
        if (queue.first() !== item) return
        if (!sent) {
            if (nanoTime() - item.start >= 100_000_000L) metrics.expired() else metrics.rejected()
            drops.incrementAndGet()
            if (key.resets(item.data)) forgetTcp(key)
        }
        queue.removeFirst()
        packets--
        bytes -= item.data.size
        // A replacement SYN may already be waiting behind the old run.
        while (queue.firstOrNull()?.cancelled == true) {
            metrics.rejected()
            drops.incrementAndGet()
            packets--
            bytes -= queue.removeFirst().data.size
        }
        val next = queue.firstOrNull()
        if (next == null) queues.remove(key) else turns.addLast(next)
    }

    // One runnable drains a busy period on the dedicated writer. Each active
    // flow gets one turn before a backlogged flow can take another. The empty
    // check and the handoff to a future enqueue share the same monitor.
    private val drain = Runnable {
        while (true) {
            val item = synchronized(this) {
                if (turns.isEmpty()) {
                    draining = false
                    return@Runnable
                }
                turns.removeFirst()
            }
            forward(item)
        }
    }

    private fun forward(item: Pending) {
        try {
            val wait = System.nanoTime() - item.enqueued
            val key = item.key
            val data = item.data
            // Only an owner-checked SYN can bootstrap TCP state.
            val uid = item.owner ?: flows.current(key)?.uid
            val ref = uid?.let { item.ready[receiver.policy.keyFor(it)] }
            val metrics = routes.metrics.toPeer(ref)
            metrics.queued(item.depth)
            metrics.waited(wait)
            if (!live(item) || !receiver.policy.usable || uid == null || ref == null ||
                !routes.permits(ref, key.protocol)) {
                return advance(item, metrics, false)
            }
            val binding = flows.admit(key, data, ref, uid) ?: return advance(item, metrics, false)
            val sent = write(data, ref) {
                live(item) && flows.current(key) === binding && routes.permits(ref, key.protocol) &&
                    receiver.policy.usable
            }
            if (sent) flows.observe(key, binding, data, reply = false)
            else flows.rejected(key, binding, data)
            advance(item, metrics, sent)
        } catch (e: Exception) {
            stop(Fault.PEER_WRITE, e)
        }
    }

    // Recheck the destination owner of delayed UDP responses as well. The
    // kernel may have reassigned the port before the new app sent a packet.
    inline fun accepts(
        packet: ByteArray, size: Int, ref: RouteRef, deliver: (RouteFlows.Binding) -> Unit = {}
    ): Boolean {
        val metrics = routes.metrics.fromPeer(ref)
        if (closed || !receiver.policy.usable) return reject(metrics)
        val key = FlowKey.parse(packet, size, reply = true) ?: return reject(metrics)
        val binding = flows.current(key) ?: return reject(metrics)
        if (binding.ref != ref || !routes.permits(ref, key.protocol)) return reject(metrics)
        if (key.protocol == 17) {
            val last = incoming
            val addresses = if (last?.key == key) last else FlowKey.Endpoints(key).also { incoming = it }
            val before = System.nanoTime()
            val current = try { addresses.owner(receiver.owner) } catch (e: Exception) {
                stop(Fault.VPN_READ, e)
                return false
            }
            metrics.lookup(System.nanoTime() - before)
            if (current != binding.uid) {
                if (current >= 0) flows.quarantine(key)
                return reject(metrics)
            }
        }
        if (closed || flows.current(key) !== binding || !routes.permits(ref, key.protocol) ||
            !receiver.policy.usable) return reject(metrics)
        // Keep a reset eligible for the same bounded TUN retry as data.
        // observe checks identity, so an intervening SYN cannot be removed.
        try {
            deliver(binding)
        } finally {
            flows.observe(key, binding, packet, reply = true)
        }
        return true
    }

    private fun reject(metrics: PacketMetrics): Boolean {
        metrics.rejected()
        return false
    }

    // A delayed Direct write is valid only for the exact original TCP binding.
    fun canRetry(packet: ByteArray, size: Int, binding: RouteFlows.Binding): Boolean {
        if (closed || !receiver.policy.usable || binding.ref.id != 0) return false
        val key = FlowKey.parse(packet, size, reply = true) ?: return false
        return key.protocol == 6 && routes.permits(binding.ref, 6) && flows.current(key) === binding
    }

    private fun stop(fault: Fault, error: Exception) {
        if (closed) return
        close()
        failed(fault, error)
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        queues.clear()
        turns.clear()
        packets = 0
        bytes = 0
        writer.shutdownNow()
    }
}
