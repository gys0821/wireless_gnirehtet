package io.github.gys0821.wgni

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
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
    private class Lane(var packets: Int = 0, var bytes: Int = 0)
    private val lanes = routes.grants.associate { it.id to Lane() }
    private val packetBudget = RouteBudget(256, lanes.size, openingReserve = 8)
    private val byteBudget = RouteBudget(512 * 1024, lanes.size, openingReserve = 12 * 1024)
    @Volatile private var policy = receiver.policy
    private val lookupFailures = AtomicInteger()
    private class Pending(
        val key: FlowKey, val data: ByteArray, val policy: RoutePolicy,
        val start: Long, val uid: Int, val ref: RouteRef, val depth: Int,
        val retransmission: RouteFlows.Binding?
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
    private val exceptions = AtomicLong()
    val lookupErrors get() = exceptions.get()
    val discarded get() = drops.get()
    val unresolved get() = unknown.get()

    // A lookup failure never authorizes a packet, nor does it retry under
    // another UID. A failed permission check is immediately terminal.
    private fun owner(addresses: FlowKey.Endpoints): Int {
        return try {
            addresses.owner(receiver.owner).also { lookupFailures.set(0) }
        } catch (e: SecurityException) {
            stop(Fault.VPN_READ, e)
            -1
        } catch (e: Exception) {
            exceptions.incrementAndGet()
            if (lookupFailures.incrementAndGet() >= 3) stop(Fault.ROUTE_POLICY, e)
            -1
        }
    }

    // The service resolves a fresh snapshot before this call. The same
    // grants and TUN remain valid. No old queued packet can switch exits.
    @Synchronized fun updatePolicy(next: RoutePolicy): Boolean {
        val old = policy
        if (closed || !old.usable || !next.usable || next.requiredKeys != old.requiredKeys) return false
        if (old === next) return true
        old.invalidate()
        flows.policyChanged(old, next)
        val packetsBeforeUpdate = packets
        queues.forEach { (key, queue) ->
            if (queue.any { key.resets(it.data) }) forgetTcp(key)
            queue.forEach {
                routes.metrics.toPeer(it.ref).rejected()
                account(it, -1)
            }
        }
        drops.addAndGet(packetsBeforeUpdate.toLong())
        queues.clear()
        turns.clear()
        policy = next
        return true
    }

    fun submit(packet: ByteArray, size: Int) {
        if (closed) return
        val snapshot = policy
        if (!snapshot.usable) {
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
        val opens = key.opens(packet)
        val existing = if (!udp && opens) existingSyn(key, packet, snapshot) else null
        val owner = if (opens && existing == null) {
            val last = outgoing
            val addresses = if (last?.key == key) last else FlowKey.Endpoints(key).also { outgoing = it }
            val before = System.nanoTime()
            val uid = owner(addresses)
            val elapsed = System.nanoTime() - before
            val metrics = routes.metrics.toPeer(if (uid < 0) null else ready[snapshot.keyFor(uid)])
            metrics.lookup(elapsed)
            if (uid < 0) {
                metrics.rejected()
                unknown.incrementAndGet()
                drops.incrementAndGet()
                return
            }
            uid
        } else null
        enqueue(key, packet, size, ready, start, owner, snapshot, existing)
    }

    // Retire an earlier connection before the lookup, even if this SYN
    // has no owner, is blocked, expires or cannot be queued.
    @Synchronized private fun existingSyn(
        key: FlowKey, packet: ByteArray, snapshot: RoutePolicy
    ): RouteFlows.Binding? {
        if (closed || snapshot !== policy || !snapshot.usable) return null
        val seq = key.tcpSequence(packet)
        val queue = queues[key]
        if (queue?.any { !it.cancelled && key.opens(it.data) && key.tcpSequence(it.data) != seq } == true) {
            queue.forEach { it.cancelled = true }
        }
        val previous = flows.current(key) ?: return null
        if (previous.initialSeq == seq) return previous
        flows.remove(key, previous)
        return null
    }

    private fun account(item: Pending, delta: Int) {
        val lane = lanes.getValue(item.ref.id)
        val size = delta * item.data.size
        packetBudget.adjust(lane.packets, lane.packets + delta)
        byteBudget.adjust(lane.bytes, lane.bytes + size)
        lane.packets += delta
        lane.bytes += size
        packets += delta
        bytes += size
    }

    @Synchronized private fun enqueue(
        key: FlowKey, packet: ByteArray, size: Int,
        ready: Map<String, RouteRef>, start: Long, owner: Int?, snapshot: RoutePolicy,
        retransmission: RouteFlows.Binding?
    ) {
        if (closed) return
        val queue = queues[key]
        val last = queue?.lastOrNull()
        val uid = owner ?: retransmission?.uid ?: last?.takeUnless { it.cancelled }?.uid
            ?: flows.current(key)?.uid
        val ref = uid?.let { ready[snapshot.keyFor(it)] }
        val udp = key.protocol == 17
        // Observe owner changes even if the new UID's route is blocked.
        // A new UDP flow may have pending packets but no binding yet.
        val valid = snapshot === policy && snapshot.usable
        val conflict = valid && udp && uid != null &&
            (!flows.checkUdpOwner(key, uid) || (last != null && (last.uid != uid || last.ref != ref)))
        if (conflict) queue?.forEach { it.cancelled = true }
        if (!valid || uid == null || ref == null || conflict) {
            routes.metrics.toPeer(ref).rejected()
            drops.incrementAndGet()
            return
        }
        val lane = lanes.getValue(ref.id)
        val opening = !udp && key.opens(packet)
        val depth = queue?.size ?: 0
        // Permit short bursts while the writer has headroom. Under load,
        // return to eight packets per flow and preserve a TCP SYN reserve.
        val saturated = queue != null && depth >= 8 && (depth >= 16 || packets >= 192 ||
            bytes >= 384 * 1024 || nanoTime() - queue.first().start >= 20_000_000L ||
            flows.current(key)?.let { it.uid == uid && it.ref == ref } != true)
        if (saturated || !packetBudget.fits(lane.packets, 1, opening) ||
            !byteBudget.fits(lane.bytes, size, opening)) {
            val meter = routes.metrics.toPeer(ref)
            meter.queued(depth)
            meter.overflow()
            drops.incrementAndGet()
            // Every retained datagram still passes owner, epoch, admission
            // and deadline checks. Never lose a reset to congestion.
            if (key.resets(packet)) {
                queue?.forEach { it.cancelled = true }
                forgetTcp(key)
            }
            return
        }
        val entry = Pending(key, packet.copyOf(size), snapshot, start, uid, ref, depth + 1, retransmission)
        account(entry, 1)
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
        !closed && !item.cancelled && item.policy === policy && item.policy.usable &&
            nanoTime() - item.start < 100_000_000L

    @Synchronized private fun advance(item: Pending, metrics: PacketMetrics, sent: Boolean) {
        val key = item.key
        val queue = queues[key] ?: return
        if (queue.first() !== item) return
        if (!sent) {
            if (nanoTime() - item.start >= 100_000_000L) metrics.expired() else metrics.rejected()
            drops.incrementAndGet()
            if (key.resets(item.data)) forgetTcp(key)
        }
        account(queue.removeFirst(), -1)
        // A replacement SYN may already be waiting behind the old run.
        while (queue.firstOrNull()?.cancelled == true) {
            metrics.rejected()
            drops.incrementAndGet()
            account(queue.removeFirst(), -1)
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
            val ref = item.ref
            val metrics = routes.metrics.toPeer(ref)
            metrics.queued(item.depth)
            metrics.waited(wait)
            // A policy update cannot interleave the check with admission
            // and leave behind a stale binding. Never hold a lock for I/O.
            val binding = synchronized(this) {
                if (live(item) && routes.permits(ref, key.protocol))
                    flows.admit(key, data, ref, item.uid, item.retransmission)
                else null
            } ?: return advance(item, metrics, false)
            val sent = write(data, ref) {
                live(item) && flows.current(key) === binding && routes.permits(ref, key.protocol) &&
                    item.policy.usable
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
        val snapshot = policy
        if (closed || !snapshot.usable) return reject(metrics)
        val key = FlowKey.parse(packet, size, reply = true) ?: return reject(metrics)
        val binding = flows.current(key) ?: return reject(metrics)
        if (binding.ref != ref || !routes.permits(ref, key.protocol)) return reject(metrics)
        if (key.protocol == 17) {
            val last = incoming
            val addresses = if (last?.key == key) last else FlowKey.Endpoints(key).also { incoming = it }
            val before = System.nanoTime()
            val current = owner(addresses)
            metrics.lookup(System.nanoTime() - before)
            if (current != binding.uid) {
                if (current >= 0) flows.quarantine(key)
                return reject(metrics)
            }
        }
        if (closed || flows.current(key) !== binding || !routes.permits(ref, key.protocol) ||
            snapshot !== policy || !snapshot.usable) return reject(metrics)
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

    // A delayed TUN write cannot cross a policy, binding or epoch change.
    fun canRetry(packet: ByteArray, size: Int, binding: RouteFlows.Binding): Boolean {
        val snapshot = policy
        if (closed || !snapshot.usable || binding.uid < 0) return false
        val key = FlowKey.parse(packet, size, reply = true) ?: return false
        return key.protocol == 6 && routes.resolve(snapshot.keyFor(binding.uid), 6) == binding.ref &&
            flows.current(key) === binding && snapshot === policy && snapshot.usable
    }

    private fun stop(fault: Fault, error: Exception) {
        synchronized(this) {
            if (closed) return
            close()
        }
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
