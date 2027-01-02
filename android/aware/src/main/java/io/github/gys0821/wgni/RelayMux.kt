package io.github.gys0821.wgni

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// Only a Bluetooth mux offers completion tracking. Keep the source's existing
// callback contract for Aware, test routes and the standalone probe build.
internal class ClassicReplies(val offer: (ByteArray, Receipt?) -> Unit) : (ByteArray) -> Unit {
    class Receipt(val current: () -> Boolean, val finish: (Boolean) -> Unit)
    override fun invoke(bytes: ByteArray) = offer(bytes, null)
}

// A's per-attempt router. Neither a blocking Rust socket nor a full VPN
// selector queue can occupy the peer reader or the other route's writer.
internal class RelayMux(
    private val registry: RouteRegistry,
    private val routes: RouteTable,
    private val state: (RouteRef, Boolean) -> Unit,
    private val write: (ByteArray, RouteRef, () -> Boolean) -> Boolean,
    private val failure: (Fault, Exception) -> Unit,
    private val classicBatch: ((List<RoutedWrite>) -> Unit)? = null,
    private val coded: CodedRouteWriter? = null
) : Closeable {
    private companion object {
        const val LIMIT = 64
        // Keep normal PAUSE/RESUME thresholds. An Aware helper can have a
        // batch in its output queue and another in the socket pair already.
        const val IPC_TCP_LIMIT = LIMIT + 2 * LIMIT
        const val IPC_DNS_RESERVE = 8
        const val TCP_RESERVE = 8
        const val MIXED_HIGH = 56
        const val MIXED_LOW = 48
        const val HIGH_PACKETS = 48
        const val LOW_PACKETS = 16
        const val HIGH_BYTES = 60 * 1024
        const val LOW_BYTES = 24 * 1024
        const val DRAIN_BATCH = 16
    }

    private class Reply(
        val key: FlowKey, val binding: RouteFlows.Binding, val bytes: ByteArray,
        val receipt: ClassicReplies.Receipt?
    ) {
        val started = System.nanoTime()
        var charge: CodedRouteWriter.Charge? = null
        var reservedDns = false
    }

    private class Slot(val grant: RouteGrant, val classic: Boolean, val coded: CodedRouteWriter?) {
        // DNS hints are local to one authenticated route and attempt. Reset
        // under the slot lock at every withdrawal before opening a new epoch.
        val queries = if (coded != null || (!classic && grant.id == 1))
            CodedDnsQueries { System.nanoTime() / 1_000_000L } else null
        val buffered get() = !classic && grant.id == 1 &&
            (active as? FlowControlledRoute)?.bufferedTcpReplies == true
        var reservedDns = 0
        @Volatile var active: RouteConnector? = null
        var watch: Closeable? = null
        @Volatile var revision = 0L
        var epoch = 1L
        val output = ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, ArrayBlockingQueue(LIMIT),
            { task -> Thread(task, "WGNI route ${grant.id}") })

        // The queue and both pressure transitions share a lock. Never perform
        // wire I/O here. setReadPaused only sets a flag and wakes the selector.
        val lock = ReentrantLock()
        val space = lock.newCondition()
        val replies = ArrayDeque<Reply>(LIMIT)
        @Volatile var bytes = 0
        var tcpPackets = 0
        var tcpBytes = 0
        var paused = false
        private var inFlight = 0
        var finish = 0L // Only used by the shared writer.

        fun detach() = lock.withLock {
            val old = active
            active = null
            queries?.clear()
            if (classic) replies.forEach {
                it.receipt?.finish?.invoke(false)
                if (coded != null) coded.release(checkNotNull(it.charge))
            }
            replies.clear()
            reservedDns = 0
            inFlight = 0
            bytes = 0
            tcpPackets = 0
            tcpBytes = 0
            paused = false // Never resume a revoked connector.
            space.signalAll()
            old
        }

        fun cost(item: Reply) = if (coded != null) item.bytes.size + CodedRouteWriter.OVERHEAD
            else item.bytes.size + if (classic) RouteFrameCodec.HEADER else 0

        fun take(room: Int = Int.MAX_VALUE, index: Int = 0): Reply? = lock.withLock {
            val item = replies.getOrNull(index) ?: return null
            if (item.bytes.size + RouteFrameCodec.HEADER > room) return null
            replies.removeAt(index)
            if (item.reservedDns) reservedDns--
            if (coded != null) coded.release(checkNotNull(item.charge))
            bytes -= cost(item)
            if (item.key.protocol == 6) {
                tcpPackets--
                tcpBytes -= item.bytes.size
            }
            if (classic) inFlight += cost(item) else resume()
            if (grant.id == 0) space.signal()
            item
        }

        fun atLimit(high: Int) = if (classic) bytes + inFlight >= high else tcpBytes >= HIGH_BYTES
        fun canRefill(item: Reply, high: Int) = replies.size < MIXED_LOW &&
            (!classic || bytes + inFlight + cost(item) <= high / 2)

        fun completed(item: Reply, high: Int) = lock.withLock {
            if (active?.ref != item.binding.ref) return
            inFlight -= cost(item)
            if (bytes + inFlight <= high / 2) resume()
        }

        private fun resume() {
            if (paused && replies.size <= MIXED_LOW && tcpPackets <= LOW_PACKETS && tcpBytes <= LOW_BYTES) {
                paused = false
                (active as? FlowControlledRoute)?.setReadPaused(false)
            }
        }
    }

    private var recordLimit = RoutedWrite.MAX_BYTES
    @Volatile private var classicHigh = 12 * 1024
    private val slots = routes.grants.associate { it.id to Slot(it, classicBatch != null, coded) }
    private val order = slots.values.toList()
    private val flows = routes.flows
    private val drops = AtomicLong()
    private val writer = ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, LinkedBlockingQueue(),
        { task -> Thread(task, "WGNI route responses") })
    private var virtualTime = 0L
    private val draining = AtomicBoolean()
    @Volatile private var closed = false
    val discarded get() = drops.get()
    fun relayStats(): RelayStats? = (slots[1]?.active as? FlowControlledRoute)?.relayStats()

    fun start(direct: RouteConnector) {
        val directSlot = slots.getValue(0)
        synchronized(this) {
            if (closed) return direct.close()
            directSlot.active = direct
        }
        state(direct.ref, true)
        for (slot in order) {
            if (slot === directSlot || closed) continue
            state(RouteRef(slot.grant.id, slot.epoch), false)
            val source = registry.source(slot.grant)
            val handle = source.watch { ready ->
                if (ready) synchronized(this) {
                    val revision = ++slot.revision
                    schedule { enable(slot, source, revision) }
                } else disable(slot, null)
            }
            synchronized(this) {
                if (closed) handle.close() else slot.watch = handle
            }
        }
    }

    private fun schedule(action: () -> Unit) {
        if (closed) return
        try {
            writer.execute {
                if (!closed) try { action() } catch (e: Exception) {
                    if (!closed) failure(Fault.PEER_WRITE, e)
                }
            }
        } catch (_: RejectedExecutionException) {
            // The attempt closed between the check and submission.
        }
    }

    private fun advance(slot: Slot): RouteRef {
        if (slot.epoch >= 0xffff_ffffL) throw IOException("Route epoch exhausted")
        return RouteRef(slot.grant.id, ++slot.epoch)
    }

    // Only the writer changes epochs. The source must also check its own
    // availability on open, bind and send in case a notification is queued.
    private fun enable(slot: Slot, source: RouteSource, revision: Long) {
        val opener = synchronized(this) {
            if (slot.active != null || closed || slot.revision != revision) return
            source.capture { !closed && slot.revision == revision } ?: return
        }
        val ref = advance(slot)
        // Binding can call Android services. Keep the shared response writer
        // available for the other routes while a connector is opening.
        try {
            synchronized(slot.output) {
                if (closed || slot.revision != revision) return
                slot.output.execute { open(slot, opener, revision, ref) }
            }
        } catch (_: RejectedExecutionException) {
            // Closed during admission. The route is still blocked.
        }
    }

    private fun open(slot: Slot, source: RouteOpener, revision: Long, ref: RouteRef) {
        synchronized(this) { if (closed || slot.revision != revision) return }
        val broken = AtomicBoolean()
        val connector = try {
            val respond: (ByteArray) -> Unit = if (classicBatch == null) { bytes -> receive(ref, bytes) }
                else ClassicReplies { bytes, receipt -> offer(ref, bytes, receipt) }
            source.open(ref, respond, {
                broken.set(true)
                disable(slot, ref)
            })
        } catch (_: Exception) {
            return // The previously published state remains blocked.
        }
        synchronized(this) {
            if (closed || broken.get() || connector.ref != ref || slot.revision != revision)
                return connector.close()
            slot.active = connector
            schedule {
                if (slot.active === connector) state(ref, true)
            }
        }
    }

    private fun disable(slot: Slot, expected: RouteRef?) {
        val old = synchronized(this) {
            if (expected != null && slot.active?.ref != expected) return
            slot.revision++
            val connector = slot.detach()
            synchronized(slot.output) { slot.output.queue.clear() }
            if (connector == null) return
            schedule { state(advance(slot), false) }
            connector
        }
        runCatching { old.close() }
    }

    private fun reject(meter: PacketMetrics) {
        meter.rejected()
        drops.incrementAndGet()
    }

    private fun overflow(meter: PacketMetrics, depth: Int) {
        meter.queued(depth)
        if (depth < LIMIT) meter.limited() else meter.overflow()
        drops.incrementAndGet()
    }

    fun submit(ref: RouteRef, packet: ByteArray, size: Int) {
        val slot = slots[ref.id]
        val connector = slot?.active
        val meter = routes.metrics.fromPeer(ref)
        val key = FlowKey.parse(packet, size)
        if (closed || connector == null || connector.ref != ref || key == null ||
            size > 1500 || !routes.permits(ref, key.protocol)) {
            reject(meter)
            return
        }
        // Serialize all producers per route. Only the worker can shrink the
        // queue between the depth check and registration. Never wait for I/O.
        synchronized(slot.output) {
            if (closed || slot.active !== connector) {
                reject(meter)
                return
            }
            if (key.protocol == 17 && slot.grant.supports(6)) {
                val depth = slot.output.queue.size
                if (depth >= LIMIT - TCP_RESERVE) {
                    overflow(meter, depth)
                    return
                }
            }
            val data = packet.copyOf(size)
            val started = System.nanoTime()
            try {
                slot.output.execute { send(slot, connector, ref, key, data, meter, started) }
                meter.queued(slot.output.queue.size)
            } catch (_: RejectedExecutionException) {
                if (closed) reject(meter) else overflow(meter, LIMIT)
            }
        }
    }

    private fun send(
        slot: Slot, connector: RouteConnector, ref: RouteRef, key: FlowKey, data: ByteArray,
        meter: PacketMetrics, started: Long
    ) {
        meter.waited(System.nanoTime() - started)
        if (closed || slot.active !== connector || !routes.permits(ref, key.protocol)) {
            reject(meter)
            return
        }
        val binding = flows.admit(key, data, ref, -1)
        if (binding == null) {
            reject(meter)
            return
        }
        try {
            if (slot.queries != null && key.protocol == 17 && key.remotePort == 53) slot.lock.withLock {
                if (slot.active === connector && (coded != null || slot.buffered))
                    slot.queries.observe(data, data.size)
            }
            // Register before handoff, including for synchronous replies.
            if (closed || slot.active !== connector || !connector.trySend(OwnedPacket(data))) {
                flows.rejected(key, binding, data)
                reject(meter)
            } else flows.observe(key, binding, data, reply = false)
        } catch (e: Exception) {
            if (closed || slot.active !== connector) return
            if (ref.id == 0) failure(Fault.RELAY_WRITE, e) else disable(slot, ref)
        }
    }

    // Both relays transfer ownership of the exact-length array to the mux.
    fun receive(ref: RouteRef, packet: ByteArray) = offer(ref, packet, null)

    private fun offer(ref: RouteRef, packet: ByteArray, receipt: ClassicReplies.Receipt?) {
        val slot = slots[ref.id]
        val key = FlowKey.parse(packet, packet.size, reply = true)
        val binding = key?.let(flows::current)
        val meter = routes.metrics.toPeer(ref)
        if (closed || slot?.active?.ref != ref || key == null || binding == null ||
            binding.ref != ref || !routes.permits(ref, key.protocol)) {
            reject(meter)
            receipt?.finish?.invoke(false)
            return
        }
        if (enqueue(slot, Reply(key, binding, packet, receipt), meter)) drain()
        else receipt?.finish?.invoke(false)
    }

    private fun current(slot: Slot, item: Reply): Boolean {
        val ref = item.binding.ref
        return !closed && slot.active?.ref == ref && flows.current(item.key) === item.binding &&
            routes.permits(ref, item.key.protocol) && item.receipt?.current?.invoke() != false
    }

    private fun enqueue(slot: Slot, item: Reply, meter: PacketMetrics): Boolean = slot.lock.withLock {
        // A single queue owns ordering, expiry and withdrawal. Only allow
        // the extra TCP slots after asking the helper to pause. Match DNS
        // to a request once, so arbitrary UDP cannot occupy the reserve.
        val dns = item.key.protocol == 17 && item.key.remotePort == 53 &&
            current(slot, item) && slot.queries?.consume(item.bytes, item.bytes.size) == true
        val buffered = slot.paused && slot.buffered
        item.reservedDns = buffered && dns && slot.replies.size >= MIXED_LOW &&
            slot.reservedDns < IPC_DNS_RESERVE
        val limit = when {
            item.reservedDns -> IPC_TCP_LIMIT + IPC_DNS_RESERVE
            buffered && item.key.protocol == 6 -> IPC_TCP_LIMIT + slot.reservedDns
            else -> LIMIT
        }
        // Only the dedicated Rust reader may wait. Rust has already advanced
        // its TCP sequence, so it must not skip a byte on a transient stall.
        while (slot.replies.size >= limit && current(slot, item)) {
            if (slot.grant.id != 0 || item.key.protocol != 6) {
                overflow(meter, slot.replies.size)
                return false
            }
            try {
                slot.space.await(100, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                if (!closed) throw e
                break
            }
        }
        if (!current(slot, item)) {
            reject(meter)
            return false
        }
        // UDP sockets remain readable while TCP is paused. Leave room for
        // recovery instead of letting datagrams refill every drained slot.
        val high = coded?.high ?: classicHigh
        val kind = coded?.kind(item.bytes, item.bytes.size, dns)
        if (slot.paused && item.key.protocol == 17 && kind != CodedRouteWriter.Kind.DNS &&
            !item.reservedDns && !slot.canRefill(item, high)) {
            overflow(meter, slot.replies.size)
            return false
        }
        if (coded != null) {
            do {
                item.charge = coded.reserve(checkNotNull(kind), item.bytes.size)
                if (item.charge != null) break
                // Never block a VPN selector. Its TCP data can retransmit,
                // while the Rust reader must keep every byte until accepted.
                if (slot.grant.id != 0 || item.key.protocol != 6) {
                    overflow(meter, slot.replies.size)
                    return false
                }
                try {
                    slot.space.await(100, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    if (!closed) throw e
                }
                if (!current(slot, item)) {
                    reject(meter)
                    return false
                }
            } while (true)
        }
        if (item.key.protocol == 6) {
            slot.tcpPackets++
            slot.tcpBytes += item.bytes.size
        }
        if (item.reservedDns) slot.reservedDns++
        slot.replies.addLast(item)
        slot.bytes += slot.cost(item)
        meter.queued(slot.replies.size)
        if (slot.grant.id != 0 && !slot.paused &&
            (slot.tcpPackets >= HIGH_PACKETS || slot.atLimit(high) || slot.replies.size >= MIXED_HIGH)) {
            (slot.active as? FlowControlledRoute)?.let {
                slot.paused = true
                meter.paused()
                it.setReadPaused(true)
            }
        }
        true
    }

    // Compete by bytes already served, without banking credit on an idle
    // route. A minimum packet charge bounds a run of tiny ACKs to 16 turns
    // against a 16 KiB Rust packet. Queued IP packets remain whole and FIFO.
    private fun nextSlot(): Slot? {
        var best: Slot? = null
        for (slot in order) {
            if (slot.bytes == 0) slot.finish = 0L
            else if (best == null || slot.finish < best.finish) best = slot
        }
        return best
    }

    // Gather only complete, already queued frames. Never wait for a second
    // ACK or hold a slot lock during a Bluetooth write. Charge packet turns as
    // we select them, but commit flow state and tickets only after the write.
    private fun sendClassic(batch: (List<RoutedWrite>) -> Unit) {
        val packets = ArrayList<RoutedWrite>(8)
        val items = ArrayList<Reply>(8)
        var room = recordLimit
        do {
            val slot = nextSlot() ?: break
            val item = slot.take(if (items.isEmpty()) Int.MAX_VALUE else room) ?: break
            val ref = item.binding.ref
            routes.metrics.toPeer(ref).waited(System.nanoTime() - item.started)
            items.add(item)
            packets.add(RoutedWrite(item.bytes, ref) { current(slot, item) })
            virtualTime = maxOf(virtualTime, slot.finish)
            slot.finish = virtualTime + maxOf(1024, item.bytes.size)
            room -= item.bytes.size + RouteFrameCodec.HEADER
            // Commit a reset before checking any later reply against the
            // same binding. The reset can retire it at the end of this write.
            if (item.key.resets(item.bytes)) break
        } while (room > 0 && items.size < 8 && writer.queue.isEmpty())
        if (items.isEmpty()) return
        try {
            val start = System.nanoTime()
            batch(packets)
            val elapsed = (System.nanoTime() - start) / 1_000_000
            var written = 0
            for (frame in packets) if (frame.sent) written += frame.bytes.size + RouteFrameCodec.HEADER
            // Use completed bulk writes as a pressure hint. Aim for a 32 ms
            // record and at most about 250 ms queued behind a slow writer.
            // Shrink immediately but recover gradually after buffered writes.
            if (written >= 512) {
                val rate = written / elapsed.coerceIn(1L, 60_000L).toInt()
                recordLimit = (rate * 32).coerceIn(512, minOf(recordLimit + 512, RoutedWrite.MAX_BYTES))
                classicHigh = (rate * 250).coerceIn(3072, minOf(classicHigh + 1024, 24 * 1024))
            }
        } finally {
            for (i in items.indices) {
                val item = items[i]
                val frame = packets[i]
                item.receipt?.finish?.invoke(frame.sent)
                slots.getValue(frame.ref.id).completed(item, classicHigh)
                if (frame.sent) flows.observe(item.key, item.binding, item.bytes, reply = true)
                else reject(routes.metrics.toPeer(frame.ref))
            }
        }
    }

    // All queue entries are validated IPv4 TCP or UDP. Only a flow head
    // may overtake, and the flow of the entire active split is pinned.
    private fun priority(active: FlowKey, le: CodedRouteWriter, send: (List<RoutedWrite>) -> Unit) {
        if (closed || writer.queue.isNotEmpty()) return
        for (rank in 2 downTo 1) for (slot in order) {
            if (slot.bytes == 0) continue
            val item = slot.lock.withLock {
                for (i in slot.replies.indices) {
                    val candidate = slot.replies[i]
                    if (candidate.key == active || le.rank(checkNotNull(candidate.charge)) != rank) continue
                    if ((0 until i).any { slot.replies[it].key == candidate.key }) continue
                    return@withLock slot.take(index = i)
                }
                null
            } ?: continue
            sendCoded(slot, item, le, send, promoted = true)
            return
        }
    }

    // One writer, no extra send queue. While it owns a large Rust reply,
    // yield at each TCP boundary to at most one expedited record. Only the
    // completed original can advance the binding and confirm a relay ticket.
    private fun sendCoded(
        slot: Slot, head: Reply, le: CodedRouteWriter, send: (List<RoutedWrite>) -> Unit,
        promoted: Boolean = false
    ) {
        val charge = checkNotNull(head.charge)
        val ack = charge.kind == CodedRouteWriter.Kind.ACK
        val items = ArrayList<Reply>(if (ack) 4 else 1)
        items.add(head)
        if (ack) slot.lock.withLock {
            while (items.size < 4) {
                val next = slot.replies.firstOrNull() ?: break
                if (next.binding !== head.binding || next.charge?.kind != CodedRouteWriter.Kind.ACK) break
                items.add(checkNotNull(slot.take()))
            }
        }
        // Rust can also be waiting for a shared byte reservation released
        // by the other route. Never acquire one slot lock inside another.
        if (slot.grant.id != 0) slots.getValue(0).let { direct ->
            direct.lock.withLock { direct.space.signal() }
        }
        val frames = items.map { item ->
            val ref = item.binding.ref
            routes.metrics.toPeer(ref).waited(System.nanoTime() - item.started)
            virtualTime = maxOf(virtualTime, slot.finish)
            slot.finish = virtualTime + maxOf(1024, slot.cost(item))
            RoutedWrite(item.bytes, ref) { current(slot, item) }
        }
        try {
            if (ack || promoted) le.record(frames, charge, promoted, send)
            else {
                val boundary: () -> Unit = {
                    // draining stays true throughout this call. The only
                    // other writer jobs are ordered route transitions. Give
                    // one the next record boundary instead of delaying a
                    // BLOCKED state behind an entire 16 KiB Rust download.
                    // No slot or wire lock is held. The next part checks its
                    // binding again, even if this was its own withdrawal.
                    if (!closed) {
                        val transition = writer.queue.poll()
                        if (transition != null) transition.run()
                        else priority(head.key, le, send)
                    }
                }
                boundary()
                le.download(frames.single(), charge, boundary, send)
            }
        } finally {
            for (i in items.indices) {
                val item = items[i]
                val frame = frames[i]
                item.receipt?.finish?.invoke(frame.sent)
                slot.completed(item, le.high)
                if (frame.sent) flows.observe(item.key, item.binding, item.bytes, reply = true)
                else reject(routes.metrics.toPeer(frame.ref))
            }
        }
    }

    private fun drain() {
        if (!draining.compareAndSet(false, true)) return
        schedule {
            try {
                // At most one drain is submitted. Any work queued behind us
                // is a route transition, so let it run after the current frame.
                repeat(DRAIN_BATCH) {
                    if (closed || writer.queue.isNotEmpty()) return@schedule
                    if (coded != null) {
                        val slot = nextSlot() ?: return@schedule
                        val item = slot.take() ?: return@repeat
                        sendCoded(slot, item, coded, checkNotNull(classicBatch))
                        return@repeat
                    }
                    if (classicBatch != null) {
                        if (order.none { it.bytes != 0 }) return@schedule
                        sendClassic(classicBatch)
                        return@repeat
                    }
                    val slot = nextSlot() ?: return@schedule
                    val item = slot.take() ?: return@repeat
                    val meter = routes.metrics.toPeer(item.binding.ref)
                    meter.waited(System.nanoTime() - item.started)
                    if (write(item.bytes, item.binding.ref) { current(slot, item) }) {
                        virtualTime = maxOf(virtualTime, slot.finish)
                        slot.finish = virtualTime + maxOf(1024, item.bytes.size)
                        flows.observe(item.key, item.binding, item.bytes, reply = true)
                    } else reject(meter)
                }
            } finally {
                draining.set(false)
                if (order.any { it.bytes != 0 }) drain()
            }
        }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        writer.shutdownNow()
        for (slot in order) {
            slot.watch?.close()
            slot.output.shutdownNow()
            runCatching { slot.detach()?.close() }
        }
    }
}
