package io.github.gys0821.wgni

// Only counters leave the receiver. A final drop contributes to exactly one
// bucket, even if it carries both data and a connection control flag.
internal data class TcpDropStats(
    val synAck: Long = 0, val ack: Long = 0, val data: Long = 0, val finRst: Long = 0, val other: Long = 0
) {
    val total get() = synAck + ack + data + finRst + other
}

// The retry policy accepts whole IPv4 packets without IP options. TCP options
// count toward the header, so an ACK with options alone still has no payload.
internal fun tunTcpHeaderSize(packet: ByteArray, size: Int): Int {
    if (size !in 40..packet.size || packet[0].toInt() != 0x45 || packet[9].toInt() != 6 ||
        packet[6].toInt() and 0xbf != 0 || packet[7].toInt() != 0 ||
        Frames.completeSize(packet, 0, size) != size) return 0
    val header = (packet[32].toInt() and 0xf0) shr 2
    return if (header in 20..(size - 20)) header else 0
}

// One tracker per receiver attempt. Call only after all retries have failed.
internal class TcpDropTracker {
    private var synAck = 0L
    private var ack = 0L
    private var data = 0L
    private var finRst = 0L
    private var other = 0L

    @Synchronized fun record(packet: ByteArray, size: Int) {
        val header = tunTcpHeaderSize(packet, size)
        if (header == 0) return
        val flags = packet[33].toInt()
        when {
            flags and 0x05 != 0 -> finRst++
            flags and 0x12 == 0x12 -> synAck++
            size > 20 + header -> data++
            flags == 0x10 -> ack++
            else -> other++
        }
    }

    @Synchronized fun sample(): TcpDropStats? {
        if (synAck == 0L && ack == 0L && data == 0L && finRst == 0L && other == 0L) return null
        return TcpDropStats(synAck, ack, data, finRst, other)
    }
}
