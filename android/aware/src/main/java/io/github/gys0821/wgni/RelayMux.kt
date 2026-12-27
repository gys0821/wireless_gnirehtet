package io.github.gys0821.wgni

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

// A's per-attempt router. Neither a blocking Rust socket nor a full VPN
// selector queue can occupy the peer reader or the other route's writer.
internal class RelayMux(
    private val registry: RouteRegistry,
    private val routes: RouteTable,
    private val state: (RouteRef, Boolean) -> Unit,
    private val write: (ByteArray, RouteRef, () -> Boolean) -> Boolean,
    private val failure: (Fault, Exception) -> Unit
) : Closeable {
    private class Reply(val key: FlowKey, val binding: RouteFlows.Binding, val bytes: ByteArray)
    private class Slot(val grant: RouteGrant) {
        @Volatile var active: RouteConnector? = null
        var watch: Closeable? = null
        @Volatile var revision = 0L
        var epoch = 1L
        val replies = ArrayBlockingQueue<Reply>(64)
        val output = ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, ArrayBlockingQueue(64),
            { task -> Thread(task, "WGNI route ${grant.id}") })
    }

    private val slots = routes.grants.associate { it.id to Slot(it) }
    private val order = slots.values.toList()
    private val flows = routes.flows
    private val drops = AtomicLong()
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "WGNI route responses") }
    private val draining = AtomicBoolean()
    @Volatile private var closed = false
    val discarded get() = drops.get()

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
            slot.output.execute { open(slot, opener, revision, ref) }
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
            slot.output.queue.clear()
            slot.replies.clear()
            val connector = slot.active ?: return
            slot.active = null
            schedule { state(advance(slot), false) }
            connector
        }
        runCatching { old.close() }
    }

    fun submit(ref: RouteRef, packet: ByteArray, size: Int) {
        val slot = slots[ref.id]
        val connector = slot?.active
        val key = FlowKey.parse(packet, size)
        if (closed || connector == null || connector.ref != ref || key == null ||
            size > 1500 || !routes.permits(ref, key.protocol)) {
            drops.incrementAndGet()
            return
        }
        val data = packet.copyOf(size)
        try {
            slot.output.execute {
                if (closed || slot.active !== connector || !routes.permits(ref, key.protocol)) {
                    drops.incrementAndGet()
                    return@execute
                }
                val binding = flows.admit(key, data, ref, -1)
                if (binding == null) {
                    drops.incrementAndGet()
                    return@execute
                }
                try {
                    // Register before handoff, including for synchronous replies.
                    if (closed || slot.active !== connector || !connector.trySend(OwnedPacket(data))) {
                        flows.rejected(key, binding, data)
                        drops.incrementAndGet()
                    } else flows.observe(key, binding, data, reply = false)
                } catch (e: Exception) {
                    if (closed || slot.active !== connector) return@execute
                    if (ref.id == 0) failure(Fault.RELAY_WRITE, e) else disable(slot, ref)
                }
            }
        } catch (_: RejectedExecutionException) {
            drops.incrementAndGet()
        }
    }

    // Input arrays are owned by this attempt. The Rust reader must copy
    // its reusable buffer before calling here, like the VPN relay does.
    fun receive(ref: RouteRef, packet: ByteArray) {
        val slot = slots[ref.id]
        val key = FlowKey.parse(packet, packet.size, reply = true)
        val binding = key?.let(flows::current)
        if (closed || slot?.active?.ref != ref || key == null || binding == null ||
            binding.ref != ref || !routes.permits(ref, key.protocol) ||
            !enqueue(slot, Reply(key, binding, packet))) {
            drops.incrementAndGet()
            return
        }
        drain()
    }

    private fun current(slot: Slot, item: Reply): Boolean {
        val ref = item.binding.ref
        return !closed && slot.active?.ref == ref && flows.current(item.key) === item.binding &&
            routes.permits(ref, item.key.protocol)
    }

    private fun enqueue(slot: Slot, item: Reply): Boolean {
        val queue = slot.replies
        if (!queue.offer(item)) {
            // Rust advances TCP sequence numbers on loopback delivery. Only
            // its dedicated reader can wait here without blocking a selector.
            if (slot.grant.id != 0 || item.key.protocol != 6) return false
            try {
                while (!queue.offer(item, 100, TimeUnit.MILLISECONDS)) {
                    if (!current(slot, item)) return false
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                if (!closed) throw e // End this attempt instead of skipping TCP bytes.
                return false
            }
        }
        // close() can clear the queue while offer() is waiting. If already
        // dequeued, the writer owns the final check and discard accounting.
        return current(slot, item) || !queue.remove(item)
    }

    // One response per ID per pass. Rescheduling leaves room for STATE
    // changes and avoids monopolizing the worker during a continuous stream.
    private fun drain() {
        if (!draining.compareAndSet(false, true)) return
        schedule {
            try {
                for (slot in order) {
                    val item = slot.replies.poll() ?: continue
                    val sent = write(item.bytes, item.binding.ref) { current(slot, item) }
                    if (sent) flows.observe(item.key, item.binding, item.bytes, reply = true)
                    else drops.incrementAndGet()
                }
            } finally {
                draining.set(false)
                if (order.any { it.replies.isNotEmpty() }) drain()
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
            slot.replies.clear()
            runCatching { slot.active?.close() }
        }
    }
}
