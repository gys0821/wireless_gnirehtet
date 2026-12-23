package io.github.gys0821.wgni

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

class TcpDropWatchTest {
    private var now = 0L
    private val watch = TcpDropWatch { now }

    private fun data(seq: Int = 100, port: Int = 443, flags: Int = 0x18, size: Int = 120): ByteArray {
        val packet = relayTcpPacket(size, flags)
        ByteBuffer.wrap(packet).putShort(20, port.toShort()).putInt(24, seq)
        return sealRelayPacket(packet)
    }

    private fun ack(number: Int = 100, port: Int = 443, flags: Int = 0x10, size: Int = 40): ByteArray {
        val packet = data(port = port, flags = flags, size = size)
        val ip = ByteBuffer.wrap(packet)
        ip.putInt(12, ip.getInt(16)).putInt(16, 0xcb007105.toInt())
        ip.putShort(20, ip.getShort(22)).putShort(22, port.toShort())
        ip.putInt(28, number)
        return sealRelayPacket(packet)
    }

    private fun drop(p: ByteArray) = watch.downlink(p, p.size, dropped = true)
    private fun send(p: ByteArray) = watch.uplink(p, p.size)

    @Test fun onlyAnExactSubsequentAckStartsTheStallClock() {
        send(ack())
        val packet = data()
        drop(packet)
        packet.fill(0) // The receiver immediately reuses its read buffer.
        send(ack(99))
        send(ack(flags = 0x08))
        now = 6_000
        assertEquals(0, watch.stalled())
        send(ack(flags = 0x18, size = 60)) // Piggybacked ACK.
        now += 4_999
        send(ack())
        assertEquals(0, watch.stalled())
        now++
        assertEquals(1, watch.stalled())
        send(ack(101))
        send(ack())
        now += 5_000
        assertEquals(0, watch.stalled())
    }

    @Test fun bothAddressesAndPortsMustMatchInReverse() {
        drop(data())
        for (i in 12..23) send(ack().apply { this[i] = (this[i] + 1).toByte() })
        now = 5_000
        assertEquals(0, watch.stalled())
        send(ack())
        now += 5_000
        assertEquals(1, watch.stalled())
        send(ack(200, port = 444))
        assertEquals(1, watch.stalled())
    }

    @Test fun progressAcrossWrapClearsOnlyCoveredHolesAndCountsFlowsOnce() {
        drop(data(-16))
        drop(data(64))
        drop(data(-16))
        send(ack(-16))
        now += 5_000
        assertEquals(1, watch.stalled())
        send(ack(64))
        assertEquals(0, watch.stalled())
        send(ack(-1))
        send(ack(Int.MIN_VALUE + 64))
        now += 5_000
        assertEquals(1, watch.stalled())
        send(ack(65))
        assertEquals(0, watch.stalled())
    }

    @Test fun plainAcksSuccessfulWritesMalformedPacketsAndFragmentsAreNotGaps() {
        watch.downlink(data(), 120, dropped = false)
        drop(data(size = 40, flags = 0x10))
        drop(data(size = 52).apply { this[32] = 0x80.toByte() }) // 32-byte TCP header only.
        drop(data(size = 40).apply { this[32] = 0x60 })
        drop(data().apply { this[0] = 0x46 })
        drop(data().apply { this[6] = 0x20 })
        drop(data().apply { this[7] = 1 })
        drop(data().apply { this[9] = 17 })
        watch.downlink(data(), 119, dropped = true)
        watch.downlink(data(), 121, dropped = true)
        send(ack())
        now += 5_000
        assertEquals(0, watch.stalled())
        val reused = data().copyOf(65535)
        watch.downlink(reused, 120, dropped = true)
        send(ack(size = 52).apply { this[32] = 0x80.toByte() })
        now += 5_000
        assertEquals(1, watch.stalled())
    }

    @Test fun aFinInEitherDirectionCannotProveThatAnEarlierGapWasFilled() {
        drop(data())
        send(ack())
        now = 5_000
        assertEquals(1, watch.stalled())
        val fin = data(seq = 180, flags = 0x11, size = 40)
        drop(fin)
        send(ack())
        now = 10_000
        assertEquals(1, watch.stalled())
        watch.downlink(fin, fin.size, dropped = false)
        send(ack(flags = 0x11))
        assertEquals(1, watch.stalled())
        send(ack(181, flags = 0x11))
        assertEquals(0, watch.stalled())
    }

    @Test fun resetAndTupleReuseClearEitherDirection() {
        for (flag in listOf(0x04, 0x02)) {
            drop(data())
            drop(data(port = 444))
            send(ack())
            send(ack(port = 444))
            now += 5_000
            assertEquals(2, watch.stalled())
            send(ack(flags = flag))
            assertEquals(1, watch.stalled())
            val end = data(port = 444, flags = flag, size = 40)
            drop(end)
            assertEquals(1, watch.stalled())
            watch.downlink(end, end.size, dropped = false)
            assertEquals(0, watch.stalled())
        }
    }

    @Test fun duplicateDropsAndAcksDoNotRefreshExpiryAndClosedWatchStaysEmpty() {
        drop(data())
        send(ack())
        now = 29_999
        drop(data())
        send(ack())
        assertEquals(1, watch.stalled())
        now++
        assertEquals(0, watch.stalled())
        drop(data())
        send(ack())
        now += 5_000
        assertEquals(1, watch.stalled())
        watch.close()
        drop(data())
        send(ack())
        now += 5_000
        assertEquals(0, watch.stalled())
    }

    @Test fun evictsOldestFlowAndBoundsBurstTrackingPerFlow() {
        for (port in 1..129) {
            drop(data(port = port))
            send(ack(port = port))
        }
        now += 5_000
        assertEquals(128, watch.stalled())
        send(ack(101, port = 1))
        assertEquals(128, watch.stalled())
        for (seq in 200..500 step 100) drop(data(seq, 129))
        send(ack(500, 129)) // The fifth hole was not tracked.
        now += 5_000
        assertEquals(127, watch.stalled())
    }
}
