package io.github.gys0821.wgni

// gnirehtet can return 16 KiB TCP packets. On LE Coded that can hold up
// IPv4 delivery and peer controls for seconds. Split only the relay's plain
// data packets, before framing and encryption on the A-to-B path.
internal class CodedTcp(
    maxTx: Int? = null,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    companion object {
        const val MTU = 1500
        private const val MEDIUM = 1024
        const val MIN_SEGMENT = 768
        private const val IP = 20
        private const val HEADERS = IP + 20
        private const val TCP = 6
        private const val ACK = 0x10
        private const val PUSH_ACK = 0x18
        private const val MAX_TRIM = 32

        // Only the fixed, empty SYN-ACK from the relay and conventional
        // empty Android SYNs qualify. Unsupported extensions stay FIFO.
        fun validSyn(packet: ByteArray, size: Int, reply: Boolean): Boolean {
            if (size !in HEADERS..80 || size > packet.size || (reply && size != HEADERS) ||
                packet[0].toInt() != 0x45 || packet.word(2) != size || packet[9].toInt() != TCP ||
                packet.word(6) and 0xbfff != 0 || packet.word(20) == 0 || packet.word(22) == 0 ||
                packet[32].toInt() and 255 != (size - IP) * 4 || size % 4 != 0 ||
                packet[33].toInt() != (if (reply) 0x12 else 0x02) || packet.word(38) != 0 ||
                (!reply && (packet.word(28) != 0 || packet.word(30) != 0))) return false
            return validOptions(packet, size) && checksum(packet, 0, IP) == 0 && tcpChecksum(packet, size) == 0
        }

        private fun validOptions(packet: ByteArray, size: Int): Boolean {
            var pos = HEADERS
            var seen = 0
            while (pos < size) {
                val kind = packet[pos++].toInt() and 255
                when (kind) {
                    0 -> return (pos until size).all { packet[it].toInt() == 0 }
                    1 -> continue
                }
                if (pos >= size) return false
                val len = packet[pos++].toInt() and 255
                if (len < 2 || pos + len - 2 > size) return false
                when (kind) {
                    2 -> if (len != 4 || packet.word(pos) == 0) return false // MSS
                    3 -> if (len != 3 || packet[pos].toInt() !in 0..14) return false // window scale
                    4 -> if (len != 2) return false // SACK permitted
                    8 -> if (len != 10) return false // timestamp
                    else -> return false
                }
                val bit = 1 shl kind
                if (seen and bit != 0) return false
                seen = seen or bit
                pos += len - 2
            }
            return true
        }

        // The last eight IPv4 header bytes are the pseudo-header addresses.
        // Add the protocol and TCP length to complete the pseudo-header sum.
        private fun tcpChecksum(packet: ByteArray, size: Int) = checksum(packet, 12, size, TCP + size - IP)

        private fun checksum(packet: ByteArray, start: Int, end: Int, seed: Int = 0): Int {
            var sum = seed.toLong()
            var i = start
            while (i + 1 < end) {
                sum += packet.word(i)
                i += 2
            }
            if (i < end) sum += (packet[i].toInt() and 255) shl 8
            while (sum > 0xffff) sum = (sum and 0xffffL) + (sum ushr 16)
            return sum.toInt() xor 0xffff
        }

        private fun ByteArray.word(at: Int) =
            ((this[at].toInt() and 255) shl 8) or (this[at + 1].toInt() and 255)
    }

    // The LE CoC peer's maximum SDU size, independent of ATT and the link-layer PDU.
    private val transmitSize = maxTx?.takeIf { it in 23..0xffff }

    // One instance per provider sender. This limit includes the IP and TCP headers
    // and has no effect on the VPN MTU, the CoC or other connections.
    private val segment = ByteArray(MTU)
    @Volatile var limit = MTU
        private set
    private var lastWrite = Long.MIN_VALUE
    private var slowWrites = 0
    private var quickWrites = 0
    private var quickSince = 0L

    // Measure completed writes, including the wait for the shared writer. A
    // tiny final segment is not evidence of recovery. Ignore gaps between bursts.
    private fun write(packet: ByteArray, size: Int, send: (ByteArray, Int) -> Unit) {
        if (size < MIN_SEGMENT) return send(packet, size)
        val start = clock()
        send(packet, size)
        val end = clock()
        if (lastWrite != Long.MIN_VALUE && start - lastWrite >= 5_000) {
            slowWrites = 0
            quickWrites = 0
        }
        lastWrite = end
        val elapsed = end - start
        // Two long waits in four writes allow for short bursts of socket
        // buffering. Require sustained recovery before trying a larger size.
        slowWrites = ((slowWrites shl 1) and 0xf) or (if (elapsed >= 1_000) 1 else 0)
        if (elapsed > 400 || limit == MTU) quickWrites = 0
        else if (quickWrites++ == 0) quickSince = start
        limit = when {
            slowWrites.countOneBits() >= 2 -> if (limit == MTU) MEDIUM else MIN_SEGMENT
            quickWrites >= 8 && end - quickSince >= 2_000 -> if (limit == MIN_SEGMENT) MEDIUM else MTU
            else -> return
        }
        slowWrites = 0
        quickWrites = 0
    }

    // Android can divide a single encrypted write into multiple CoC SDUs.
    // Trim a small overflow only when the tail still fits in the same number
    // of TCP packets and the whole remaining packet needs fewer socket writes.
    private fun payloadLimit(remaining: Int, cap: Int): Int {
        val normal = cap - HEADERS
        val tx = transmitSize ?: return normal
        val trim = (cap + BluetoothProtocol.RECORD_OVERHEAD) % tx
        if (remaining <= normal || trim !in 1..MAX_TRIM || cap - trim < MIN_SEGMENT) return normal
        val aligned = normal - trim
        val full = (remaining - 1) / normal // All records except the last.
        if (remaining > (full + 1) * aligned) return normal

        fun writes(payload: Int) = (payload + HEADERS + BluetoothProtocol.RECORD_OVERHEAD + tx - 1) / tx
        fun total(payload: Int) = full * writes(payload) + writes(remaining - full * payload)
        return if (total(aligned) < total(normal)) aligned else normal
    }

    /**
     * Returns the number of packets sent. [send] consumes the first n bytes
     * synchronously and must not modify or retain the buffer. One scratch
     * buffer is reused across segments. Any send failure aborts the transfer.
     */
    fun forward(
        packet: ByteArray, size: Int, betweenSegments: () -> Unit = {}, send: (ByteArray, Int) -> Unit
    ): Int {
        require(size in 0..packet.size)
        if (size < MIN_SEGMENT || !eligible(packet, size)) {
            send(packet, size)
            return 1
        }
        if (size <= limit) {
            write(packet, size, send)
            return 1
        }

        val split = Split(packet, size)
        while (split.hasNext) {
            if (split.count > 0) betweenSegments()
            split.sendNext(send)
        }
        return split.count
    }

    // A queued competitor may be resumed later, even as the adaptive cap
    // changes. No cursor retains a scratch buffer or an extra packet copy.
    fun splitForTurn(packet: ByteArray): Split? =
        if (packet.size > limit && eligible(packet, packet.size)) Split(packet, packet.size) else null

    inner class Split internal constructor(private val packet: ByteArray, private val size: Int) {
        private val id = packet.word(4)
        private val sequence = (packet.word(24) shl 16) or packet.word(26)
        private var start = HEADERS
        private var cap = limit
        private var payload = payloadLimit(size - start, cap)
        var count = 0
            private set
        val hasNext get() = start < size

        // Called only on the writer thread. The previous send consumed
        // its buffer synchronously, possibly for a different flow.
        fun sendNext(send: (ByteArray, Int) -> Unit) {
            check(hasNext)
            if (cap != limit) {
                cap = limit
                payload = payloadLimit(size - start, cap)
            }
            val end = minOf(size, start + payload)
            val length = HEADERS + (end - start)
            packet.copyInto(segment, endIndex = HEADERS)
            packet.copyInto(segment, HEADERS, start, end)

            // IP IDs wrap at 16 bits. Only payload advances the 32-bit
            // sequence number. Preserve ACK, window and the final PSH.
            segment.putWord(2, length)
            segment.putWord(4, id + count)
            val seq = sequence + (start - HEADERS)
            segment.putWord(24, seq ushr 16)
            segment.putWord(26, seq)
            segment[33] = if (end == size) packet[33] else ACK.toByte()

            segment.putWord(10, 0)
            segment.putWord(36, 0)
            segment.putWord(10, checksum(segment, 0, IP))
            segment.putWord(36, tcpChecksum(segment, length))
            write(segment, length, send)
            count++
            start = end
        }
    }

    // Classic may advance only an intact, option-free relay ACK past a
    // split download. A damaged packet stays in its original FIFO position.
    fun validAck(packet: ByteArray) =
        packet.size == HEADERS && packet[33].toInt() == ACK && eligible(packet, packet.size)

    private fun eligible(packet: ByteArray, size: Int): Boolean {
        if (packet[0].toInt() != 0x45 || packet.word(2) != size || packet[9].toInt() != TCP) return false
        val fragment = packet.word(6)
        if (fragment != 0 && fragment != 0x4000) return false // Only DF may be set.
        if (packet[32].toInt() != 0x50 || packet.word(38) != 0) return false
        val flags = packet[33].toInt()
        if (flags != ACK && flags != PUSH_ACK) return false
        // Never turn a corrupt packet into valid segments by recomputing its checksums.
        return checksum(packet, 0, IP) == 0 && tcpChecksum(packet, size) == 0
    }

    private fun ByteArray.putWord(at: Int, value: Int) {
        this[at] = (value ushr 8).toByte()
        this[at + 1] = value.toByte()
    }
}
