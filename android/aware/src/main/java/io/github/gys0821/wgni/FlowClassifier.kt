package io.github.gys0821.wgni

import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// Pin the available epochs before lookup. The owner of a socket tuple
// can change while a datagram or a data-bearing SYN waits in the queue.
internal class FlowClassifier(
    private val receiver: ReceiverRoutes,
    private val routes: RouteTable,
    private val write: (ByteArray, RouteRef, () -> Boolean) -> Boolean,
    private val failed: (Fault, Exception) -> Unit,
    private val nanoTime: () -> Long = receiver.nanoTime,
    classicBatch: ((List<RoutedWrite>) -> Unit)? = null,
    private val coded: CodedRouteWriter? = null,
    private val resets: PolicyResets? = null
) : Closeable {
    private companion object {
        const val MAX_PACKETS = 256
        const val MAX_BYTES = 512 * 1024
        const val BASE = 8
        const val NORMAL = 16
        const val UDP_BURST = 32
        const val DEADLINE_NS = 100_000_000L
        const val CLASSIC_MAX_AGE_NS = 2_000_000_000L
    }

    private class Lane(var packets: Int = 0, var bytes: Int = 0)
    private val lanes = routes.grants.associate { it.id to Lane() }
    private val packetBudget = RouteBudget(MAX_PACKETS, lanes.size, openingReserve = 8)
    private val byteBudget = RouteBudget(MAX_BYTES, lanes.size, openingReserve = 12 * 1024)
    @Volatile private var policy = receiver.policy
    // One identity spans every packet selected for a Classic record. Taking
    // it again at the commit point also catches suspend/resume of this policy.
    val currentApproval get() = policy.approval ?: synchronized(this) { policy.approval }

    // A live edit temporarily invalidates the old object while rebasing its
    // queues under this lock. A real package suspension remains blocked.
    private fun snapshot() = policy.let { if (it.usable) it else synchronized(this) { policy } }
    private val lookupFailures = AtomicInteger()
    private class Pending(
        val key: FlowKey, val data: ByteArray, var policy: RoutePolicy,
        val start: Long, val uid: Int, val ref: RouteRef,
        val retransmission: RouteFlows.Binding?, var approval: Any,
        val charge: CodedRouteWriter.Charge?
    ) {
        val enqueued = System.nanoTime()
        var cancelled = false
        var checked = start
        var checks = 0
        var staged: RouteFlows.Binding? = null
    }
    private val classic = classicBatch?.let { Classic(it) }
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "WGNI app packets") }
    private val queues = HashMap<FlowKey, ArrayDeque<Pending>>()
    private val turns = ArrayDeque<Pending>()
    private var draining = false
    private var inFlight: Pending? = null
    // The reply workers can race each other when replacing an
    // immutable address pair, but always use the pair for their own key.
    @Volatile private var outgoing: FlowKey.Endpoints? = null
    @Volatile private var incoming: FlowKey.Endpoints? = null
    private val flows = routes.flows.also { it.vpnResets = resets }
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

    // A live list edit can preserve work for an unchanged UID. Never extend
    // its owner deadline, change the captured route or revive work that saw
    // an earlier suspension. All policy/approval rewrites hold this monitor.
    @Synchronized fun updatePolicy(next: RoutePolicy): Boolean {
        val old = policy
        val before = old.approval ?: return false
        val after = next.approval ?: return false
        if (closed || next.requiredKeys != old.requiredKeys) return false
        if (old === next) return true
        val unchanged = mutableMapOf<Int, Boolean>()
        fun keep(uid: Int) = unchanged.getOrPut(uid) { old.sameRoute(uid, next) }
        old.invalidate()
        flows.policyChanged(old, next, resets)
        replies.updatePolicy(before, after, ::keep)
        val entries = queues.entries.iterator()
        while (entries.hasNext()) {
            val (key, queue) = entries.next()
            val head = queue.first()
            queue.removeAll { item ->
                if (item.approval === before && keep(item.uid)) {
                    item.policy = next
                    item.approval = after
                    false
                } else {
                    if (key.resets(item.data)) forgetTcp(key)
                    // A writer can be outside the monitor at commit. It will
                    // report the actual result in advance, even for stale work.
                    if (item !== inFlight && item.staged == null) {
                        routes.metrics.toPeer(item.ref).rejected()
                        drops.incrementAndGet()
                    }
                    account(item, -1)
                    true
                }
            }
            // A replacement SYN may follow a cancelled run of the same tuple.
            val first = queue.firstOrNull()
            if (first == null) entries.remove()
            else if (first !== head && first.staged == null) turns.addLast(first)
        }
        turns.removeAll { it.policy !== next }
        policy = next
        if (resets?.pending == true) wake()
        return true
    }

    // A Classic batch can straddle an edit after packing. Validate the
    // entire included set against one approval before committing its bytes.
    @Synchronized fun batchCurrent(batch: List<RoutedWrite>) =
        !closed && policy.usable && batch.all { !it.included || it.current() }

    fun submit(packet: ByteArray, size: Int) {
        if (closed) return
        val snapshot = snapshot()
        val approval = snapshot.approval
        if (approval == null) {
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
        enqueue(key, packet, size, ready, start, owner, snapshot, existing, approval)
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
        return flows.matchingSyn(key, seq)
    }

    private fun account(item: Pending, delta: Int) {
        val lane = lanes.getValue(item.ref.id)
        val size = delta * item.data.size
        if (delta < 0 && item.charge != null) checkNotNull(coded).release(item.charge)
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
        retransmission: RouteFlows.Binding?, approval: Any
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
        val valid = snapshot === policy && snapshot.approval === approval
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
        val charge = coded?.let { sender ->
            val kind = sender.kind(packet, size, udp && key.remotePort == 53 && sender.query(packet, size))
            sender.reserve(kind, size) ?: run {
                routes.metrics.toPeer(ref).limited()
                drops.incrementAndGet()
                discardReset(key, packet, queue)
                return
            }
        }
        val entry = Pending(key, packet.copyOf(size), snapshot, start, uid, ref, retransmission, approval, charge)
        account(entry, 1)
        routes.metrics.toPeer(ref).queued(depth + 1)
        if (queue == null) {
            queues[key] = ArrayDeque<Pending>(1).apply { addLast(entry) }
            turns.addLast(entry)
            wake()
        } else queue.addLast(entry)
    }

    // Called under the classifier lock, also by Classic ownership completions.
    private fun wake() {
        if (!closed && !draining) {
            draining = true
            writer.execute(drain)
        }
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

    private fun eligible(item: Pending) = !closed && !item.cancelled &&
        item.policy === policy && item.policy.approval === item.approval

    private fun expired(item: Pending, now: Long) =
        now - item.checked >= DEADLINE_NS || (classic != null && now - item.start >= CLASSIC_MAX_AGE_NS)

    @Synchronized private fun live(item: Pending) = eligible(item) && !expired(item, nanoTime())

    @Synchronized private fun current(item: Pending, binding: RouteFlows.Binding) =
        live(item) && flows.current(item.key) === binding && routes.permits(item.ref, item.key.protocol) &&
            item.policy.approval === item.approval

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
            if (expired(item, nanoTime())) metrics.expired() else metrics.rejected()
            drops.incrementAndGet()
            if (key.resets(item.data)) forgetTcp(key)
        }
        account(queue.removeFirst(), -1)
        // A replacement SYN may already be waiting behind the old run.
        while (queue.firstOrNull()?.let { it.cancelled && it.staged == null } == true) {
            metrics.rejected()
            drops.incrementAndGet()
            account(queue.removeFirst(), -1)
        }
        val next = queue.firstOrNull()
        if (next == null) queues.remove(key) else if (next.staged == null) turns.addLast(next)
    }

    // Use the original serialized writer. One reset per turn keeps a large
    // edit from starving data, and a later SYN cannot overtake its own RST
    // between validation and commit. No locks held during either write.
    private fun resetOne() {
        val sender = resets ?: return
        if (!sender.pending) return
        val reset = synchronized(this) {
            if (closed) return
            sender.take()
        } ?: return
        val binding = reset.binding
        fun current() = !closed && policy.usable && flows.stillRetired(reset.key, binding)
        try {
            if (sender.notifyClient(reset, ::current) == null) return
        } catch (e: Exception) {
            return stop(Fault.VPN_WRITE, e)
        }
        if (reset.localOnly) return
        fun peerCurrent() = current() && routes.permits(binding.ref, 6)
        if (!peerCurrent()) return
        try {
            write(sender.packet(reset, toClient = false), binding.ref, ::peerCurrent)
        } catch (e: Exception) {
            stop(Fault.PEER_WRITE, e)
        }
    }

    // One runnable drains a busy period on the dedicated writer. Each active
    // flow gets one turn before a backlogged flow can take another. The empty
    // check and the handoff to a future enqueue share the same monitor.
    private val drain = Runnable {
        if (classic != null) {
            try {
                classic.drain()
            } catch (e: Exception) {
                stop(Fault.PEER_WRITE, e)
            }
            return@Runnable
        }
        while (true) {
            resetOne()
            val item = synchronized(this) {
                if (turns.isEmpty()) {
                    if (resets?.pending == true && !closed) return@synchronized null
                    draining = false
                    return@Runnable
                }
                turns.removeFirst().also { inFlight = it }
            } ?: continue
            forward(item)
        }
    }

    // A slow RFCOMM write can outlive a queued packet's original 100 ms
    // owner decision. Never extend that decision or change its route. Keep
    // the original budgeted entry and require a fresh Android lookup for
    // exactly the same UID. Only one such call can be pending per route.
    private inner class Classic(private val send: (List<RoutedWrite>) -> Unit) {
        private inner class Path {
            val worker = Executors.newSingleThreadExecutor { Thread(it, "WGNI Classic UID") }
            var checking: Pending? = null
            var finish = 0L
        }

        private val paths = routes.grants.associate { it.id to Path() }
        private var service = 0L
        private var limit = RoutedWrite.MAX_BYTES
        private val batch = ArrayList<Pending>()
        private val frames = ArrayList<RoutedWrite>()

        private fun refresh(path: Path, item: Pending, ready: CountDownLatch? = null) {
            path.checking = item
            item.checks++
            path.worker.execute {
                val key = item.key
                val start = nanoTime()
                val before = System.nanoTime()
                val uid = owner(FlowKey.Endpoints(key))
                routes.metrics.toPeer(item.ref).lookup(System.nanoTime() - before, key.protocol)
                synchronized(this@FlowClassifier) {
                    path.checking = null
                    if (closed) return@synchronized
                    if (uid >= 0 && key.protocol == 17) flows.checkUdpOwner(key, uid)
                    // A late result can still reveal a changed owner. Do not
                    // invalidate a replacement SYN or clear a new policy's queue.
                    val queue = queues[key]
                    if (queue?.firstOrNull() === item && eligible(item)) {
                        when {
                            uid < 0 -> {
                                unknown.incrementAndGet()
                                item.cancelled = true
                            }
                            uid != item.uid -> {
                                // Later ACKs/data must not inherit a TCP binding
                                // whose owner we have just seen change. Keep
                                // any independently classified replacement SYN.
                                forgetTcp(key)
                                for (pending in queue) {
                                    if (key.protocol == 6 && pending.uid != item.uid && key.opens(pending.data)) break
                                    pending.cancelled = true
                                }
                            }
                            nanoTime() - start >= DEADLINE_NS -> item.cancelled = true
                            else -> item.checked = start
                        }
                    }
                    wake()
                }
                ready?.countDown()
            }
        }

        // If *all* heads lost their owner decisions behind one slow write,
        // let a SYN start revalidation first, before another bulk record
        // consumes its remaining queue budget. Give it at most the usual
        // 1.5 ms Classic coalescing interval, once and outside every lock.
        private fun opening(): CountDownLatch? {
            if (turns.size < 2) return null
            val now = nanoTime()
            var syn: Pending? = null
            for (item in turns) {
                if (now - item.checked < DEADLINE_NS) return null
                if (syn == null && item.checks == 0 && item.key.protocol == 6 && item.key.opens(item.data) &&
                    eligible(item) && now - item.start < CLASSIC_MAX_AGE_NS &&
                    paths.getValue(item.ref.id).checking == null && routes.permits(item.ref, 6)) syn = item
            }
            val item = syn ?: return null
            return CountDownLatch(1).also { refresh(paths.getValue(item.ref.id), item, it) }
        }

        // Serve the least charged active route first, FIFO among its flow
        // heads. A pending Android call never stalls other eligible flows.
        // LE alternates priority and fair turns whenever expedited packets
        // keep arriving. Only flow heads participate, never a later packet
        // behind a delayed or revalidating packet of the same tuple.
        private var promoted = false

        private fun next(): Int {
            val now = nanoTime()
            var best = -1
            var priority = -1
            var rank = 0
            var finish = Long.MAX_VALUE
            for (i in turns.indices) {
                val item = turns[i]
                val path = paths.getValue(item.ref.id)
                if (path.checking === item && eligible(item) && now - item.start < CLASSIC_MAX_AGE_NS) continue
                if (eligible(item) && now - item.checked >= DEADLINE_NS &&
                    now - item.start < CLASSIC_MAX_AGE_NS && item.checks < 2 &&
                    routes.permits(item.ref, item.key.protocol)) {
                    if (path.checking == null) refresh(path, item)
                    continue
                }
                if (coded != null && !promoted) {
                    val candidate = coded.rank(checkNotNull(item.charge))
                    if (candidate > rank) {
                        rank = candidate
                        priority = i
                    }
                }
                if (path.finish < finish) {
                    best = i
                    finish = path.finish
                }
            }
            if (coded != null) {
                promoted = priority >= 0 && best != priority
                if (promoted) return priority
            }
            return best
        }

        private fun stage(item: Pending): Boolean {
            val key = item.key
            val ref = item.ref
            if (!live(item) || !routes.permits(ref, key.protocol)) return false
            val binding = flows.admit(key, item.data, ref, item.uid, item.retransmission) ?: return false
            item.staged = binding
            batch.add(item)
            frames.add(RoutedWrite(item.data, ref) { current(item, binding) })
            val path = paths.getValue(ref.id)
            service = maxOf(service, path.finish)
            path.finish = service + maxOf(512, item.data.size + RouteFrameCodec.HEADER)
            return true
        }

        // No secondary queue. Items stay charged until their actual write
        // result is known, including each individual entry in a mixed batch.
        private fun collect(): Int {
            var size = 0
            while (size < limit && batch.size < 32) {
                val index = next()
                if (index < 0) break
                val item = turns[index]
                val cost = item.data.size + RouteFrameCodec.HEADER
                if (size != 0 && size + cost > limit) break
                turns.removeAt(index)
                val meter = routes.metrics.toPeer(item.ref)
                meter.waited(System.nanoTime() - item.enqueued)
                if (!stage(item)) {
                    advance(item, meter, false)
                    continue
                }
                size += cost
                // One LE record per turn. Large uplink IPs (especially
                // QUIC) always stay whole and get a fresh commit check.
                if (coded != null) return size
            }

            // A lone established flow can also fill a record. Never stage
            // past a SYN, FIN or reset, nor depend on a first handoff whose
            // outcome is still unknown. Preserve tuple order on completion.
            if (batch.size == 1 && turns.isEmpty()) {
                val head = batch.first()
                val key = head.key
                val queue = queues.getValue(key)
                if (queue.size > 1 && groupable(head) &&
                    flows.canBorrow(key, head.uid, head.ref, requireSent = true)) {
                    for (i in 1 until queue.size) {
                        val item = queue[i]
                        val cost = item.data.size + RouteFrameCodec.HEADER
                        if (size + cost > limit || !groupable(item) || !stage(item)) break
                        routes.metrics.toPeer(item.ref).waited(System.nanoTime() - item.enqueued)
                        size += cost
                    }
                }
            }
            return size
        }

        private fun groupable(item: Pending) =
            item.key.protocol == 17 || item.data[33].toInt() and 7 == 0

        fun drain() {
            while (true) {
                resetOne()
                synchronized(this@FlowClassifier) { opening() }?.await(1500, TimeUnit.MICROSECONDS)
                val size = synchronized(this@FlowClassifier) {
                    collect().also {
                        if (it == 0 && (closed || resets?.pending != true)) {
                            draining = false
                            return
                        }
                    }
                }
                if (size == 0) continue
                if (coded != null) coded.record(frames, checkNotNull(batch.first().charge), promoted, send)
                else sendClassic(size)
                for (i in batch.indices) {
                    val item = batch[i]
                    val binding = checkNotNull(item.staged)
                    val sent = frames[i].sent
                    if (sent) flows.observe(item.key, binding, item.data, reply = false)
                    else flows.rejected(item.key, binding, item.data)
                    advance(item, routes.metrics.toPeer(item.ref), sent)
                }
                batch.clear()
                frames.clear()
            }
        }

        private fun sendClassic(size: Int) {
            val before = nanoTime()
            send(frames)
            // Keep at least one complete IP, but reduce the next burst
            // when a whole record monopolizes the writer for >50 ms.
            val duration = nanoTime() - before
            if (duration > 50_000_000L) {
                limit = minOf(limit, maxOf(512, (size * 50_000_000L / duration).toInt()))
            } else if (duration < 20_000_000L && size >= limit / 2) {
                limit = minOf(RoutedWrite.MAX_BYTES, limit + 512)
            }
        }

        fun close() = paths.values.forEach { it.worker.shutdownNow() }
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
            val sent = write(data, ref) { current(item, binding) }
            if (sent) flows.observe(key, binding, data, reply = false)
            else flows.rejected(key, binding, data)
            advance(item, metrics, sent)
        } catch (e: Exception) {
            stop(Fault.PEER_WRITE, e)
        }
    }

    // A STATE frame has already retired the previous epoch in RouteTable.
    // Remove that route's backlog even if a native lookup has not returned.
    @Synchronized fun routeChanged(ref: RouteRef) {
        replies.retire(ref.id)
        if (resets?.pending == true) wake()
    }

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
        val key = item.key
        val binding = item.binding
        fun valid() = synchronized(this) {
            !closed && policy.approval === item.approval &&
                routes.permits(binding.ref, 17) && flows.current(key) === binding
        }
        val age = nanoTime() - item.start
        metrics.waited(age)
        if (!valid()) return reject(metrics)
        if (age >= DEADLINE_NS) return expire(metrics)
        // No locks held across Android IPC. A queued response can never
        // borrow a later binding, even if its tuple and UID match.
        if (!matchesOwner(key, binding, metrics)) return reject(metrics)
        // Same order as updatePolicy and RouteTable.update. Only the single
        // nonblocking write and binding observation are inside the barrier.
        fun commit(): Boolean? = synchronized(this) {
            synchronized(policy) {
                synchronized(routes) {
                    synchronized(flows) {
                        if (!valid() || nanoTime() - item.start >= DEADLINE_NS) return null
                        val ok = item.sink.write(item.packet) ?: return null
                        flows.observe(key, binding, item.packet, reply = true)
                        ok
                    }
                }
            }
        }
        var written = commit() ?: return if (nanoTime() - item.start >= DEADLINE_NS) expire(metrics) else reject(metrics)
        if (!written) {
            metrics.tunBusy()
            // A DNS response may wait only on its own route's UDP worker.
            // Do not sleep in the admission barrier or reuse the first lookup.
            fun retryWrite(): Boolean? =
                if (!valid() || nanoTime() - item.start >= DEADLINE_NS ||
                    !matchesOwner(key, binding, metrics)) null else commit()
            written = coded?.retryDns(item.packet, ::retryWrite)
                ?: item.sink.retryDns(item.packet, ::retryWrite)
            if (!written) metrics.tunLost()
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
        deliver: (RouteFlows.Binding) -> Boolean = { true }
    ): Boolean {
        val metrics = routes.metrics.fromPeer(ref)
        if (closed) return reject(metrics)
        val key = FlowKey.parse(packet, size, reply = true) ?: return reject(metrics)
        // Publish the packet and its approval in one turn with respect to
        // updatePolicy. Otherwise an unchanged reply can miss queue migration
        // and enter the new lane bearing the previous approval.
        if (key.protocol == 17 && udp != null) {
            val start = nanoTime()
            return synchronized(this) {
                val approval = policy.approval ?: return reject(metrics)
                val binding = flows.current(key) ?: return reject(metrics)
                if (closed || binding.ref != ref || !routes.permits(ref, 17)) return reject(metrics)
                replies.offer(key, binding, approval, packet, size, start, udp, metrics)
            }
        }
        val snapshot = snapshot()
        val approval = snapshot.approval ?: return reject(metrics)
        val binding = flows.current(key) ?: return reject(metrics)
        if (binding.ref != ref || !routes.permits(ref, key.protocol)) return reject(metrics)
        if (key.protocol == 17 && !matchesOwner(key, binding, metrics)) return reject(metrics)
        // Serialize only with the reset of this socket. A policy change
        // must not snapshot RCV.NXT between a TUN write and observe().
        // No route, classifier or flow-table lock spans the retry wait.
        synchronized(binding) {
            if (closed || flows.current(key) !== binding || !routes.permits(ref, key.protocol) ||
                snapshot !== policy || approval !== snapshot.approval) return reject(metrics)
            // A failed data write cannot advance RCV.NXT. RST still retires
            // the original binding, never a replacement SYN.
            val vpnTcp = ref.id == 1 && key.protocol == 6
            if (vpnTcp && size == 40 && packet[33].toInt() == 0x14) flows.alignReset(key, binding, packet)
            if (deliver(binding) || key.resets(packet)) flows.observe(key, binding, packet, reply = true)
            else if (vpnTcp) flows.missedReply(key, binding, packet)
        }
        return true
    }

    private fun reject(metrics: PacketMetrics): Boolean {
        metrics.rejected()
        return false
    }

    // A delayed TUN write cannot cross a policy, binding or epoch change.
    fun canRetry(packet: ByteArray, size: Int, binding: RouteFlows.Binding): Boolean {
        val snapshot = snapshot()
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
        flows.vpnResets = null
        replies.close()
        inFlight = null
        if (coded != null) queues.values.forEach { queue ->
            queue.forEach { coded.release(checkNotNull(it.charge)) }
        }
        queues.clear()
        turns.clear()
        packets = 0
        bytes = 0
        classic?.close()
        writer.shutdownNow()
    }
}
