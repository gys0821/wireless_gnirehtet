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
    private companion object {
        const val MAX_PACKETS = 256
        const val MAX_BYTES = 512 * 1024
        const val BASE = 8
        const val NORMAL = 16
        const val UDP_BURST = 32
        const val DEADLINE_NS = 100_000_000L
    }

    private class Lane(var packets: Int = 0, var bytes: Int = 0)
    private val lanes = routes.grants.associate { it.id to Lane() }
    private val packetBudget = RouteBudget(MAX_PACKETS, lanes.size, openingReserve = 8)
    private val byteBudget = RouteBudget(MAX_BYTES, lanes.size, openingReserve = 12 * 1024)
    @Volatile private var policy = receiver.policy
    private val lookupFailures = AtomicInteger()
    private class Pending(
        val key: FlowKey, val data: ByteArray, val policy: RoutePolicy,
        val start: Long, val uid: Int, val ref: RouteRef,
        val retransmission: RouteFlows.Binding?
    ) {
        val enqueued = System.nanoTime()
        var cancelled = false
    }
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "WGNI app packets") }
    private val queues = HashMap<FlowKey, ArrayDeque<Pending>>()
    private val turns = ArrayDeque<Pending>()
    private var draining = false
    private var inFlight: Pending? = null
    // The reply workers can race each other when replacing an
    // immutable address pair, but always use the pair for their own key.
    @Volatile private var outgoing: FlowKey.Endpoints? = null
    @Volatile private var incoming: FlowKey.Endpoints? = null
    private val flows = routes.flows
    private var packets = 0
    private var bytes = 0
    private var udpLimit = UDP_BURST
    @Volatile private var closed = false
    private val drops = AtomicLong()
    private val unknown = AtomicLong()
    private val exceptions = AtomicLong()
    private val replies = UdpReplies(::deliverUdp, { drops.incrementAndGet() }) { stop(Fault.VPN_WRITE, it) }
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
        replies.clear()
        flows.policyChanged(old, next)
        var rejected = 0L
        queues.forEach { (key, queue) ->
            if (queue.any { key.resets(it.data) }) forgetTcp(key)
            queue.forEach {
                // A successful handoff can race this change before the writer
                // returns. Free its slot now but let advance report its result.
                if (it !== inFlight) {
                    routes.metrics.toPeer(it.ref).rejected()
                    rejected++
                }
                account(it, -1)
            }
        }
        drops.addAndGet(rejected)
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
            metrics.lookup(elapsed, key.protocol)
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
        // Leave a gap between reducing the limit and reopening it as the
        // shared queue drains. Only new admissions are affected.
        udpLimit = when {
            underPressure() -> BASE
            udpLimit == BASE && (packets >= 160 || bytes >= 320 * 1024) -> BASE
            packets >= 128 || bytes >= 256 * 1024 -> NORMAL
            udpLimit != UDP_BURST && (packets >= 96 || bytes >= 192 * 1024) -> NORMAL
            else -> UDP_BURST
        }
    }

    private fun underPressure() = packets >= 192 || bytes >= 384 * 1024

    private fun canBorrow(
        key: FlowKey, uid: Int, ref: RouteRef, depth: Int, age: Long
    ): Boolean {
        if (age >= 20_000_000L) return false
        if (key.protocol == 17) {
            if (depth >= udpLimit || (depth >= NORMAL && age >= 5_000_000L)) return false
        } else if (depth >= NORMAL || underPressure()) return false
        return flows.canBorrow(key, uid, ref, requireSent = depth >= NORMAL)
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
        // Even a late lookup must invalidate conflicting owners above.
        // Discard expired work before allocating a packet or using a slot.
        val now = nanoTime()
        if (now - start >= DEADLINE_NS) {
            routes.metrics.toPeer(ref).expired()
            drops.incrementAndGet()
            discardReset(key, packet, queue)
            return
        }
        val lane = lanes.getValue(ref.id)
        val opening = !udp && key.opens(packet)
        val depth = queue?.size ?: 0
        // Keep the original TCP ceiling. Only a previously forwarded UDP
        // flow may borrow the extra space, with a fresh owner on every packet.
        val saturated = queue != null && depth >= BASE &&
            !canBorrow(key, uid, ref, depth, now - queue.first().start)
        if (saturated || !packetBudget.fits(lane.packets, 1, opening) ||
            !byteBudget.fits(lane.bytes, size, opening)) {
            val meter = routes.metrics.toPeer(ref)
            val ceiling = if (udp) UDP_BURST else NORMAL
            if (depth >= ceiling || packets >= MAX_PACKETS || bytes + size > MAX_BYTES) meter.overflow()
            else meter.limited()
            drops.incrementAndGet()
            discardReset(key, packet, queue)
            return
        }
        val entry = Pending(key, packet.copyOf(size), snapshot, start, uid, ref, retransmission)
        account(entry, 1)
        routes.metrics.toPeer(ref).queued(depth + 1)
        if (queue == null) {
            queues[key] = ArrayDeque<Pending>(1).apply { addLast(entry) }
            turns.addLast(entry)
            if (!draining) {
                draining = true
                writer.execute(drain)
            }
        } else queue.addLast(entry)
    }

    // A reset that will not reach the writer must still retire the old flow.
    private fun discardReset(key: FlowKey, packet: ByteArray, queue: ArrayDeque<Pending>?) {
        if (!key.resets(packet)) return
        queue?.forEach { it.cancelled = true }
        forgetTcp(key)
    }

    private fun forgetTcp(key: FlowKey) {
        if (key.protocol == 6) flows.current(key)?.let { flows.remove(key, it) }
    }

    @Synchronized private fun live(item: Pending) =
        !closed && !item.cancelled && item.policy === policy && item.policy.usable &&
            nanoTime() - item.start < DEADLINE_NS

    @Synchronized private fun advance(item: Pending, metrics: PacketMetrics, sent: Boolean) {
        inFlight = null
        if (item.policy !== policy) {
            if (!sent) {
                metrics.rejected()
                drops.incrementAndGet()
            }
            return
        }
        val key = item.key
        val queue = queues[key] ?: return
        if (queue.first() !== item) return
        if (!sent) {
            if (nanoTime() - item.start >= DEADLINE_NS) metrics.expired() else metrics.rejected()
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
                turns.removeFirst().also { inFlight = it }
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

    // A STATE frame has already retired the previous epoch in RouteTable.
    // Remove that route's backlog even if a native lookup has not returned.
    fun routeChanged(ref: RouteRef) = replies.retire(ref.id)

    private fun matchesOwner(key: FlowKey, binding: RouteFlows.Binding, metrics: PacketMetrics): Boolean {
        val last = incoming
        val addresses = if (last?.key == key) last else FlowKey.Endpoints(key).also { incoming = it }
        val before = System.nanoTime()
        val current = owner(addresses)
        metrics.lookup(System.nanoTime() - before, key.protocol)
        if (current == binding.uid) return true
        // Even a late result must quarantine an observed owner change.
        if (current >= 0) flows.checkUdpOwner(key, current)
        return false
    }

    private fun deliverUdp(item: UdpReply, metrics: PacketMetrics): Boolean {
        val snapshot = policy
        val key = item.key
        val binding = item.binding
        fun valid() = !closed && snapshot === policy && snapshot.approval === item.approval &&
            routes.permits(binding.ref, 17) && flows.current(key) === binding
        val age = nanoTime() - item.start
        metrics.waited(age)
        if (!valid()) return reject(metrics)
        if (age >= DEADLINE_NS) return expire(metrics)
        // No locks held across Android IPC. A queued response can never
        // borrow a later binding, even if its tuple and UID match.
        if (!matchesOwner(key, binding, metrics)) return reject(metrics)
        // Same order as updatePolicy and RouteTable.update. Only the single
        // nonblocking write and binding observation are inside the barrier.
        val written = synchronized(snapshot) {
            synchronized(routes) {
                synchronized(flows) {
                    if (!valid()) return reject(metrics)
                    if (nanoTime() - item.start >= DEADLINE_NS) return expire(metrics)
                    val ok = item.sink.write(item.packet) ?: return reject(metrics)
                    flows.observe(key, binding, item.packet, reply = true)
                    ok
                }
            }
        }
        if (!written) {
            metrics.tunBusy()
            metrics.tunLost()
        }
        item.sink.completed(item.packet, written)
        return true
    }

    private fun expire(metrics: PacketMetrics): Boolean {
        metrics.expired()
        return false
    }

    // Production supplies a TUN sink for UDP. TCP continues on the peer
    // reader, including the existing bounded EAGAIN retry.
    inline fun accepts(
        packet: ByteArray, size: Int, ref: RouteRef, udp: UdpReplySink? = null,
        deliver: (RouteFlows.Binding) -> Unit = {}
    ): Boolean {
        val metrics = routes.metrics.fromPeer(ref)
        val snapshot = policy
        val approval = snapshot.approval ?: return reject(metrics)
        if (closed) return reject(metrics)
        val key = FlowKey.parse(packet, size, reply = true) ?: return reject(metrics)
        val binding = flows.current(key) ?: return reject(metrics)
        if (binding.ref != ref || !routes.permits(ref, key.protocol)) return reject(metrics)
        if (key.protocol == 17) {
            if (udp != null) return replies.offer(key, binding, approval, packet, size, nanoTime(), udp, metrics)
            if (!matchesOwner(key, binding, metrics)) return reject(metrics)
        }
        if (closed || flows.current(key) !== binding || !routes.permits(ref, key.protocol) ||
            snapshot !== policy || approval !== snapshot.approval) return reject(metrics)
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
        synchronized(policy) { closed = true }
        replies.close()
        inFlight = null
        queues.clear()
        turns.clear()
        packets = 0
        bytes = 0
        writer.shutdownNow()
    }
}
