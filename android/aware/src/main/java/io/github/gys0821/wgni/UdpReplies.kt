package io.github.gys0821.wgni

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

// One sink per transfer, captured with the original TUN attempt. Only the
// nonblocking write runs under the approval locks. Accounting runs afterwards.
internal interface UdpReplySink {
    fun write(packet: ByteArray): Boolean?
    fun retryDns(packet: ByteArray, write: () -> Boolean?): Boolean = false
    fun completed(packet: ByteArray, written: Boolean)
}

internal class UdpReply(
    val key: FlowKey, val binding: RouteFlows.Binding, var approval: Any,
    val packet: ByteArray, val start: Long, val sink: UdpReplySink
)

// Serialize replies within each route without ever asking the peer reader
// to wait for an Android lookup. One runnable per busy period. The pool has
// no backlog and bounds even uninterruptible lookups across old attempts.
internal class UdpReplies(
    private val deliver: (UdpReply, PacketMetrics) -> Boolean,
    private val discard: () -> Unit,
    private val failed: (Exception) -> Unit
) {
    private companion object {
        const val MAX_PACKETS = 256
        const val MAX_BYTES = 384 * 1024
        val workers = ThreadPoolExecutor(0, 32, 30L, TimeUnit.SECONDS, SynchronousQueue(),
            { task -> Thread(task, "WGNI UDP replies").apply { isDaemon = true } })
    }
    private val lanes = mutableMapOf<Int, Lane>()
    private var closed = false

    private inner class Lane(val meter: PacketMetrics) : Runnable {
        val waiting = ArrayDeque<UdpReply>()
        var active: UdpReply? = null
        var bytes = 0
        var running = false

        fun start(): Boolean {
            if (running) return true
            return try {
                workers.execute(this)
                running = true
                true
            } catch (_: RejectedExecutionException) {
                false
            }
        }

        fun clear() {
            while (waiting.isNotEmpty()) {
                bytes -= waiting.removeFirst().packet.size
                meter.rejected()
                discard()
            }
        }

        override fun run() {
            try {
                while (true) {
                    val item = synchronized(this@UdpReplies) {
                        active?.let { bytes -= it.packet.size }
                        active = waiting.removeFirstOrNull()
                        active ?: run {
                            running = false
                            return
                        }
                    }
                    if (!deliver(item, meter)) discard()
                }
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    // Count the active packet against both bounds. The caller owns the
    // reader buffer again as soon as this method returns.
    @Synchronized fun offer(
        key: FlowKey, binding: RouteFlows.Binding, approval: Any, packet: ByteArray, size: Int,
        start: Long, sink: UdpReplySink, meter: PacketMetrics
    ): Boolean {
        if (closed) {
            meter.rejected()
            return false
        }
        val lane = lanes.getOrPut(binding.ref.id) { Lane(meter) }
        val depth = lane.waiting.size + if (lane.active == null) 0 else 1
        if (depth >= MAX_PACKETS || lane.bytes + size > MAX_BYTES) {
            meter.overflow()
            return false
        }
        if (!lane.start()) {
            meter.limited()
            return false
        }
        lane.waiting.addLast(UdpReply(key, binding, approval, packet.copyOf(size), start, sink))
        lane.bytes += size
        meter.queued(depth + 1)
        return true
    }

    // Called under the classifier's commit barrier. Retain exact packets,
    // timestamps and FIFO order, including a pending lookup for a stable UID.
    @Synchronized fun updatePolicy(before: Any, after: Any, unchanged: (Int) -> Boolean) {
        fun keep(item: UdpReply): Boolean {
            if (item.approval !== before || !unchanged(item.binding.uid)) return false
            item.approval = after
            return true
        }
        val entries = lanes.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val lane = entry.value
            lane.waiting.removeAll { item ->
                if (keep(item)) false else {
                    lane.bytes -= item.packet.size
                    lane.meter.rejected()
                    discard()
                    true
                }
            }
            val active = lane.active ?: continue
            if (keep(active)) continue
            // A changed UID may still be blocked inside Android. Leave that
            // worker only its stale packet and let a fresh lane run the rest.
            if (lane.waiting.isEmpty()) {
                entries.remove()
                continue
            }
            val fresh = Lane(lane.meter)
            fresh.waiting.addAll(lane.waiting)
            lane.waiting.clear()
            fresh.bytes = lane.bytes - active.packet.size
            lane.bytes = active.packet.size
            if (!fresh.start()) fresh.clear()
            entry.setValue(fresh)
        }
    }

    // A fresh approval must not queue behind a suspended call on an old one.
    // The active worker will fail the identity check and find an empty lane.
    @Synchronized fun retire(id: Int) { lanes.remove(id)?.clear() }
    @Synchronized fun clear() {
        lanes.values.forEach { it.clear() }
        lanes.clear()
    }
    @Synchronized fun close() {
        closed = true
        clear()
    }
}
