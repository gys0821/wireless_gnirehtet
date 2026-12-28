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

// A's per-attempt router. Neither a blocking Rust socket nor a full VPN
// selector queue can occupy the peer reader or the other route's writer.
internal class RelayMux(
    private val registry: RouteRegistry,
    private val routes: RouteTable,
    private val state: (RouteRef, Boolean) -> Unit,
    private val write: (ByteArray, RouteRef, () -> Boolean) -> Boolean,
    private val failure: (Fault, Exception) -> Unit
) : Closeable {
    private companion object {
        const val LIMIT = 64
        const val TCP_RESERVE = 8
        const val MIXED_HIGH = 56
        const val MIXED_LOW = 48
        const val HIGH_PACKETS = 48
        const val LOW_PACKETS = 16
        const val HIGH_BYTES = 60 * 1024
        const val LOW_BYTES = 24 * 1024
        const val DRAIN_BATCH = 16
    }

    private class Reply(val key: FlowKey, val binding: RouteFlows.Binding, val bytes: ByteArray) {
        val started = System.nanoTime()
    }

    private class Slot(val grant: RouteGrant) {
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
        var finish = 0L // Only used by the shared writer.

        fun detach() = lock.withLock {
            val old = active
            active = null
            replies.clear()
            bytes = 0
            tcpPackets = 0
            tcpBytes = 0
            paused = false // Never resume a revoked connector.
            space.signalAll()
            old
        }

        fun take(): Reply? = lock.withLock {
            val item = replies.removeFirstOrNull() ?: return null
            bytes -= item.bytes.size
            if (item.key.protocol == 6) {
                tcpPackets--
                tcpBytes -= item.bytes.size
            }
            if (paused && replies.size <= MIXED_LOW && tcpPackets <= LOW_PACKETS && tcpBytes <= LOW_BYTES) {
                paused = false
                (active as? FlowControlledRoute)?.setReadPaused(false)
            }
            if (grant.id == 0) space.signal()
            item
        }
    }

    private val slots = routes.grants.associate { it.id to Slot(it) }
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
            source.open(ref, { reply -> receive(ref, reply) }, {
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
    fun receive(ref: RouteRef, packet: ByteArray) {
        val slot = slots[ref.id]
        val key = FlowKey.parse(packet, packet.size, reply = true)
        val binding = key?.let(flows::current)
        val meter = routes.metrics.toPeer(ref)
        if (closed || slot?.active?.ref != ref || key == null || binding == null ||
            binding.ref != ref || !routes.permits(ref, key.protocol)) {
            reject(meter)
            return
        }
        if (enqueue(slot, Reply(key, binding, packet), meter)) drain()
    }

    private fun current(slot: Slot, item: Reply): Boolean {
        val ref = item.binding.ref
        return !closed && slot.active?.ref == ref && flows.current(item.key) === item.binding &&
            routes.permits(ref, item.key.protocol)
    }

    private fun enqueue(slot: Slot, item: Reply, meter: PacketMetrics): Boolean = slot.lock.withLock {
        // Only the dedicated Rust reader may wait. Rust has already advanced
        // its TCP sequence, so it must not skip a byte on a transient stall.
        while (slot.replies.size == LIMIT && current(slot, item)) {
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
        if (slot.paused && item.key.protocol == 17 && slot.replies.size >= MIXED_LOW) {
            overflow(meter, slot.replies.size)
            return false
        }
        if (item.key.protocol == 6) {
            slot.tcpPackets++
            slot.tcpBytes += item.bytes.size
        }
        slot.replies.addLast(item)
        slot.bytes += item.bytes.size
        meter.queued(slot.replies.size)
        if (slot.grant.id != 0 && !slot.paused &&
            (slot.tcpPackets >= HIGH_PACKETS || slot.tcpBytes >= HIGH_BYTES || slot.replies.size >= MIXED_HIGH)) {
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

    private fun drain() {
        if (!draining.compareAndSet(false, true)) return
        schedule {
            try {
                // At most one drain is submitted. Any work queued behind us
                // is a route transition, so let it run after the current frame.
                repeat(DRAIN_BATCH) {
                    if (closed || writer.queue.isNotEmpty()) return@schedule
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
