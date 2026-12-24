package io.github.gys0821.wgni

import java.io.BufferedInputStream
import java.io.InputStream

// Only the relay reader uses this buffer, after the four-byte client ID.
// Reading the IPv4 header can also fetch the body and subsequent packets
// from the loopback socket. Never wait for another ACK to fill a record.
// Leave room after two full gnirehtet frames for the bounded TCP prefix
// and one DNS reply. A short read or another alignment may still split it.
internal class BluetoothRelay(input: InputStream, transport: Transport) :
    BufferedInputStream(input, 2 * 16_384 + CodedTcp.MTU + CodedDnsQueries.MAX_REPLY) {
    private var coded = false
    private var aware = false
    private var maxBytes = ACK_SIZE
    var awarePackets = 1
        private set

    init {
        this.transport(transport)
    }

    // Change policy only on the sole relay reader, between packets. Keep
    // unread bytes even when moving between Aware and Bluetooth.
    fun transport(method: Transport) {
        maxBytes = when (method) {
            Transport.CLASSIC -> CLASSIC_ACK_LIMIT
            Transport.CODED -> 4 * ACK_SIZE
            Transport.AWARE -> ACK_SIZE
            Transport.AUTO -> error("Active transport required")
        }
        coded = method == Transport.CODED
        aware = method == Transport.AWARE
    }

    // PeerWire has validated the first packet. On Aware, extend it with
    // consecutive whole IPv4 frames already in memory. Never refill, skip
    // a bad header, or split a frame to reach the byte or packet cap.
    fun appendFrames(packet: ByteArray, size: Int): Int {
        if (!aware) return appendAcks(packet, size)
        awarePackets = 1
        val limit = minOf(AWARE_BYTES, packet.size) - size
        if (limit < 20 || count - pos < 20) return size
        val bytes = buf ?: return size
        val end = minOf(count, pos + limit)
        var next = pos
        while (awarePackets < AWARE_PACKETS && end - next >= 20) {
            val n = Frames.completeSize(bytes, next, end)
            if (n == 0) break
            next += n
            awarePackets++
        }
        val extra = next - pos
        if (extra > 0) {
            bytes.copyInto(packet, size, pos, next)
            pos = next
        }
        return size + extra
    }

    fun takeBufferedAck(accept: (ByteArray, Int) -> Boolean) {
        takeBufferedControl { bytes, offset, _ -> isAck(bytes, offset) && accept(bytes, offset) }
    }

    // Consider the first ACK, SYN-ACK or UDP/53 reply behind at most two
    // complete plain TCP packets in memory. Never refill or call available().
    fun takeBufferedControl(accept: (ByteArray, Int, Int) -> Boolean) {
        if (!coded || count - pos < ACK_SIZE) return
        val bytes = buf ?: return
        var offset = pos
        var skipped = 0
        while (count - offset >= ACK_SIZE) {
            val size = Frames.completeSize(bytes, offset, count)
            if (size < ACK_SIZE) return
            val dns = bytes[offset + 9].toInt() == 17 && size <= CodedDnsQueries.MAX_REPLY &&
                canIdentify(bytes, size, offset) && bytes[offset + 20].toInt() == 0 &&
                bytes[offset + 21].toInt() == 53 && bytes[offset + 30] < 0
            // The sender verifies both checksums before committing a SYN-ACK.
            val synAck = size == ACK_SIZE && bytes[offset + 9].toInt() == 6 &&
                bytes[offset + 33].toInt() == 0x12 && canIdentify(bytes, size, offset)
            if (dns || synAck || isAck(bytes, offset)) {
                var earlier = pos
                while (earlier < offset) {
                    if (sameFlow(bytes, earlier, bytes, offset)) return
                    earlier += Frames.completeSize(bytes, earlier, offset)
                }
                // Only after the sender has copied and queued the record may
                // we fill the gap with the prefix and advance the reader.
                if (accept(bytes, offset, size)) {
                    if (offset > pos) bytes.copyInto(bytes, pos + size, pos, offset)
                    pos += size
                }
                return
            }
            if (skipped == MAX_SKIPPED) return
            if (size <= ACK_SIZE || offset - pos + size > CodedTcp.MTU ||
                !canIdentify(bytes, size, offset) || bytes[offset + 9].toInt() != 6 ||
                bytes[offset + 32].toInt() != 0x50 || bytes[offset + 38].toInt() != 0 ||
                bytes[offset + 39].toInt() != 0) return
            val flags = bytes[offset + 33].toInt()
            if (flags != 0x10 && flags != 0x18) return
            offset += size
            skipped++
        }
    }

    fun appendAcks(packet: ByteArray, size: Int): Int {
        // A receiver must authenticate the entire record before exposing
        // its first ACK. On the slower link send a leading ACK immediately
        // when it starts a fresh buffer or straddles a refill.
        if (coded && pos <= ACK_SIZE) return size
        if (size != ACK_SIZE || count - pos < ACK_SIZE || packet.size < 2 * ACK_SIZE || !isAck(packet, 0)) return size
        val limit = minOf(maxBytes, packet.size)
        var end = size
        // count - pos is entirely in memory. available() would also include
        // kernel estimates, which are unsafe for a speculative readFully().
        while (end + ACK_SIZE <= limit && count - pos >= ACK_SIZE && isAck(buf, pos)) {
            // A Coded group is scheduled as one unit, so all its ACKs
            // must have the same ordering dependencies.
            if (coded && !sameFlow(packet, buf, pos)) break
            buf.copyInto(packet, end, pos, pos + ACK_SIZE)
            pos += ACK_SIZE
            end += ACK_SIZE
        }
        return end
    }

    companion object {
        const val ACK_SIZE = 40
        const val CLASSIC_ACK_LIMIT = 8 * ACK_SIZE
        private const val AWARE_BYTES = 32 * 1024
        private const val AWARE_PACKETS = 32
        private const val MAX_SKIPPED = 2

        // The caller has validated the complete IPv4 frame. Options on the
        // IPv4 header, fragments and malformed transport headers fence FIFO.
        fun canIdentify(b: ByteArray, size: Int = b.size, offset: Int = 0): Boolean {
            if (b[offset].toInt() != 0x45 || b[offset + 6].toInt() and 0xbf != 0 ||
                b[offset + 7].toInt() != 0) return false
            return when (b[offset + 9].toInt()) {
                6 -> size >= 40 && ((b[offset + 32].toInt() and 0xf0) shr 2) in 20..(size - 20)
                17 -> size >= 28 && ((b[offset + 24].toInt() and 255) * 256 +
                    (b[offset + 25].toInt() and 255)) == size - 20
                else -> false
            }
        }

        // Both packets are TCP or UDP over ordinary IPv4. Compare protocol,
        // addresses and both ports without hashing or allocation.
        fun sameFlow(a: ByteArray, b: ByteArray, offset: Int = 0) = sameFlow(a, 0, b, offset)

        private fun sameFlow(a: ByteArray, start: Int, b: ByteArray, offset: Int): Boolean {
            if (a[start + 9] != b[offset + 9]) return false
            for (i in 12..23) if (a[start + i] != b[offset + i]) return false
            return true
        }

        // Plain IPv4 + TCP ACK emitted by gnirehtet, no payload, options or
        // fragmentation. Keep every ACK, including duplicates and window updates.
        fun isAck(b: ByteArray, i: Int) =
            b[i].toInt() == 0x45 && b[i + 2].toInt() == 0 && b[i + 3].toInt() == ACK_SIZE &&
                b[i + 6].toInt() and 0xbf == 0 && b[i + 7].toInt() == 0 && b[i + 9].toInt() == 6 &&
                b[i + 32].toInt() == 0x50 && b[i + 33].toInt() == 0x10
    }
}
