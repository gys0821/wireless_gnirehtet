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
        val data: ByteArray, val ready: Map<String, RouteRef>, val start: Long, val owner: Int?
    ) {
        var cancelled = false
    }
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "WGNI app packets") }
    private val queues = mutableMapOf<FlowKey, ArrayDeque<Pending>>()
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
            drops.incrementAndGet()
            return
        }
        val start = nanoTime()
        val key = FlowKey.parse(packet, size)
        if (key == null) {
            drops.incrementAndGet()
            return
        }
        val ready = routes.readyRoutes(key.protocol)
        // Do the lookup on the TUN reader outside all locks. Only another
        // packet from the kernel may retry an unresolved connection.
        val udp = key.protocol == 17
        val owner = if (udp || (key.opens(packet) && needsSynOwner(key, packet))) {
            val uid = try { key.owner(receiver.owner) } catch (e: Exception) {
                stop(Fault.VPN_READ, e)
                return
            }
            if (uid < 0 || (udp && !flows.checkUdpOwner(key, uid))) {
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
            drops.incrementAndGet()
            // Established TCP can retransmit the excess packet. Keep both
            // its binding and the packets already admitted in this run.
            if (key.protocol == 6 && !key.resets(packet) && flows.current(key) != null) return
            queue?.forEach { it.cancelled = true }
            forgetTcp(key)
            return
        }
        val entry = Pending(packet.copyOf(size), ready, start, owner)
        packets++
        bytes += size
        if (queue == null) {
            queues[key] = ArrayDeque<Pending>().apply { addLast(entry) }
            dispatch(key, entry)
        } else queue.addLast(entry)
    }

    private fun forgetTcp(key: FlowKey) {
        if (key.protocol == 6) flows.current(key)?.let { flows.remove(key, it) }
    }

    @Synchronized private fun live(item: Pending) =
        !closed && !item.cancelled && nanoTime() - item.start < 100_000_000L

    @Synchronized private fun pending(key: FlowKey, item: Pending): Boolean {
        if (queues[key]?.first() !== item) return false
        if (live(item) && receiver.policy.usable) return true
        advance(key, item, false)
        return false
    }

    @Synchronized private fun advance(key: FlowKey, item: Pending, sent: Boolean) {
        val queue = queues[key] ?: return
        if (queue.first() !== item) return
        if (!sent) {
            drops.incrementAndGet()
            if (key.resets(item.data)) forgetTcp(key)
        }
        queue.removeFirst()
        packets--
        bytes -= item.data.size
        // A replacement SYN may already be waiting behind the old run.
        while (queue.firstOrNull()?.cancelled == true) {
            drops.incrementAndGet()
            packets--
            bytes -= queue.removeFirst().data.size
        }
        val next = queue.firstOrNull()
        if (next == null) queues.remove(key) else dispatch(key, next)
    }

    // Only the head runs. Pending packets keep their original owner and epoch.
    private fun dispatch(key: FlowKey, item: Pending) {
        writer.execute { forward(key, item) }
    }

    private fun forward(key: FlowKey, item: Pending) {
        try {
            if (!pending(key, item)) return
            val data = item.data
            // Only an owner-checked SYN can bootstrap TCP state.
            val uid = item.owner ?: flows.current(key)?.uid ?: return advance(key, item, false)
            val routeKey = receiver.policy.keyFor(uid)
            val ref = item.ready[routeKey]
            if (ref == null || !routes.permits(ref, key.protocol)) {
                return advance(key, item, false)
            }
            val binding = flows.admit(key, data, ref, uid) ?: return advance(key, item, false)
            val sent = write(data, ref) {
                live(item) && flows.current(key) === binding && routes.permits(ref, key.protocol) &&
                    receiver.policy.usable
            }
            if (sent) flows.observe(key, binding, data, reply = false)
            else flows.rejected(key, binding, data)
            advance(key, item, sent)
        } catch (e: Exception) {
            stop(Fault.PEER_WRITE, e)
        }
    }

    // Recheck the destination owner of delayed UDP responses as well. The
    // kernel may have reassigned the port before the new app sent a packet.
    inline fun accepts(
        packet: ByteArray, size: Int, ref: RouteRef, deliver: (RouteFlows.Binding) -> Unit = {}
    ): Boolean {
        if (closed || !receiver.policy.usable) return false
        val key = FlowKey.parse(packet, size, reply = true) ?: return false
        val binding = flows.current(key) ?: return false
        if (binding.ref != ref || !routes.permits(ref, key.protocol)) return false
        if (key.protocol == 17) {
            val current = try { key.owner(receiver.owner) } catch (e: Exception) {
                stop(Fault.VPN_READ, e)
                return false
            }
            if (current != binding.uid) {
                if (current >= 0) flows.quarantine(key)
                return false
            }
        }
        if (closed || flows.current(key) !== binding || !routes.permits(ref, key.protocol) ||
            !receiver.policy.usable) return false
        // Keep a reset eligible for the same bounded TUN retry as data.
        // observe checks identity, so an intervening SYN cannot be removed.
        try {
            deliver(binding)
        } finally {
            flows.observe(key, binding, packet, reply = true)
        }
        return true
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
        packets = 0
        bytes = 0
        writer.shutdownNow()
    }
}
