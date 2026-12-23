package io.github.gys0821.wgni

import java.io.Closeable

// Debug receivers only. A TUN refusal is evidence of a hole only after a
// final drop and a subsequent cumulative ACK pointing at that exact byte.
// Keep only flow keys and sequence numbers in memory, never packet buffers.
internal class TcpDropWatch(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) : Closeable {
    private companion object {
        const val MAX_FLOWS = 128
        const val MAX_GAPS = 4
        const val STALL_MS = 5_000L
        const val EXPIRE_MS = 30_000L
        const val RESET_FLOW = 0x07 // FIN, SYN (including tuple reuse), RST
        const val ACK = 0x10
    }

    private data class Flow(val server: Int, val client: Int, val serverPort: Int, val clientPort: Int)
    private class Gap(val start: Int, val droppedAt: Long) {
        var ackAt: Long? = null
    }

    private val flows = LinkedHashMap<Flow, MutableList<Gap>>()
    private var closed = false

    @Synchronized fun downlink(packet: ByteArray, size: Int, dropped: Boolean) {
        if (closed || (!dropped && flows.isEmpty())) return
        val header = tcpHeader(packet, size)
        if (header == 0) return
        val reset = packet[33].toInt() and RESET_FLOW != 0
        if (!reset && (!dropped || size == 20 + header)) return
        val key = Flow(packet.int(12), packet.int(16), packet.word(20), packet.word(22))
        if (reset) {
            flows.remove(key)
            return
        }
        val now = clock()
        expire(now)
        val gaps = flows.getOrPut(key) {
            if (flows.size == MAX_FLOWS) flows.remove(flows.keys.first())
            ArrayList(MAX_GAPS)
        }
        // Preserve the earliest holes during a burst. Duplicate drops and
        // duplicate ACKs must not extend the observation window.
        val start = packet.int(24)
        if (gaps.size < MAX_GAPS && gaps.none { it.start == start }) gaps.add(Gap(start, now))
    }

    @Synchronized fun uplink(packet: ByteArray, size: Int) {
        if (closed || flows.isEmpty() || tcpHeader(packet, size) == 0) return
        val key = Flow(packet.int(16), packet.int(12), packet.word(22), packet.word(20))
        val gaps = flows[key] ?: return
        val flags = packet[33].toInt()
        if (flags and RESET_FLOW != 0) {
            flows.remove(key)
            return
        }
        if (flags and ACK == 0) return
        val ack = packet.int(28)
        val now = clock()
        gaps.removeAll { gap ->
            // Signed subtraction implements TCP serial comparison across
            // wrap. An old ACK (or exactly half a cycle) proves no progress.
            val progress = ack - gap.start
            if (progress == 0 && gap.ackAt == null) gap.ackAt = now
            progress > 0 || now - gap.droppedAt >= EXPIRE_MS
        }
        if (gaps.isEmpty()) flows.remove(key)
    }

    @Synchronized fun stalled(): Int {
        val now = clock()
        expire(now)
        return flows.values.count { gaps ->
            gaps.any { gap -> gap.ackAt?.let { now - it >= STALL_MS } == true }
        }
    }

    private fun expire(now: Long) {
        flows.values.removeAll { gaps ->
            gaps.removeAll { now - it.droppedAt >= EXPIRE_MS }
            gaps.isEmpty()
        }
    }

    private fun tcpHeader(packet: ByteArray, size: Int): Int {
        if (size !in 40..packet.size || packet[0].toInt() != 0x45 || packet.word(2) != size ||
            packet.word(6) and 0xbfff != 0 || packet[9].toInt() != 6) return 0
        val bytes = (packet[32].toInt() and 0xf0) shr 2
        return if (bytes in 20..(size - 20)) bytes else 0
    }

    private fun ByteArray.word(i: Int) = (this[i].toInt() and 255) * 256 + (this[i + 1].toInt() and 255)
    private fun ByteArray.int(i: Int) = (word(i) shl 16) or word(i + 2)

    @Synchronized override fun close() {
        closed = true
        flows.clear()
    }
}
