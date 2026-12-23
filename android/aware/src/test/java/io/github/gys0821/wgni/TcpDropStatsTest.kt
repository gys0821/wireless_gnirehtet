package io.github.gys0821.wgni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TcpDropStatsTest {
    private val drops = TcpDropTracker()
    private fun drop(packet: ByteArray, size: Int = packet.size) = drops.record(packet, size)

    @Test fun classifiesEachDropOnceWithControlFlagsTakingPrecedenceOverPayload() {
        assertNull(drops.sample())
        drop(relayTcpPacket(40, 0x12))
        drop(relayTcpPacket(41, 0x52)) // SYN-ACK with ECE and data.
        drop(relayTcpPacket(40, 0x10, df = false))
        drop(relayTcpPacket(52, 0x10).apply { this[32] = 0x80.toByte() }) // TCP options only.
        drop(relayTcpPacket(53, 0x10).apply { this[32] = 0x80.toByte() }) // One payload byte.
        drop(relayTcpPacket(1_500))
        drop(relayTcpPacket(41, 0x11)) // FIN-ACK with data.
        drop(relayTcpPacket(40, 0x04))
        drop(relayTcpPacket(40, 0x14))
        drop(relayTcpPacket(40, 0x02))
        val sample = requireNotNull(drops.sample())
        assertEquals(TcpDropStats(synAck = 2, ack = 2, data = 2, finRst = 3, other = 1), sample)
        assertEquals(10L, sample.total)
    }

    @Test fun ignoresNonTcpFragmentsAndMalformedPacketsOutsideTheRetryPolicy() {
        drop(codedDnsPacket(true))
        drop(ByteArray(0))
        drop(relayTcpPacket(40), 41)
        drop(relayTcpPacket(41), 40)
        drop(relayTcpPacket(40).apply { this[0] = 0x46 })
        drop(relayTcpPacket(40).apply { this[6] = 0x20 })
        drop(relayTcpPacket(40).apply { this[6] = 0x80.toByte() })
        drop(relayTcpPacket(40).apply { this[7] = 1 })
        drop(relayTcpPacket(40).apply { this[32] = 0x40 })
        drop(relayTcpPacket(40).apply { this[32] = 0x60 })
        assertNull(drops.sample())
    }

    @Test fun countsPacketsWithinTheReadLengthAndKeepsEarlierSnapshotsIndependent() {
        val buffer = relayTcpPacket(40, 0x10).copyOf(65_535)
        drop(buffer, 40)
        val first = drops.sample()
        drop(buffer, 40) // A second dropped duplicate ACK is still a separate packet.
        buffer.fill(0)
        assertEquals(TcpDropStats(ack = 1), first)
        assertEquals(TcpDropStats(ack = 2), drops.sample())
        assertNull(TcpDropTracker().sample())
    }
}
