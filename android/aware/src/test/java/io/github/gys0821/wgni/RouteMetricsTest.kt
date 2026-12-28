package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class RouteMetricsTest {
    @Test fun durationsUseAnUpperBoundAndStayIndependentBetweenRoutesAndAttempts() {
        val metrics = RouteMetrics()
        val direct = RouteRef(0, 1)
        val vpn = RouteRef(1, 4)
        val sender = metrics.toPeer(direct)
        repeat(19) { sender.lookup(64_000) }
        sender.lookup(95_000)
        sender.queued(8)
        sender.queued(2)
        sender.rejected()
        sender.expired()
        sender.overflow()
        metrics.fromPeer(vpn).waited(64_001)
        metrics.fromPeer(null).waited(0)
        metrics.toPeer(RouteRef(7, 1)).lookup(Long.MAX_VALUE)
        val first = metrics.sample()
        assertEquals(Timing(20, 64, 128), first.direct.toPeer.owner)
        assertEquals(8, first.direct.toPeer.peak)
        assertEquals(1L, first.direct.toPeer.rejected)
        assertEquals(1L, first.direct.toPeer.overflow)
        assertEquals(1L, first.direct.toPeer.expired)
        assertEquals(Timing(1, 128), first.vpn.fromPeer.wait)
        assertEquals(Timing(0, 0), first.vpn.toPeer.wait)
        assertEquals(Timing(1, 1), first.other.fromPeer.wait)
        assertEquals(Timing(1, 1L shl 54), first.other.toPeer.owner)
        sender.lookup(65_000)
        assertEquals(Timing(21, 128), metrics.sample().direct.toPeer.owner)
        assertSame(first.attempt, metrics.sample().attempt)
        assertNotSame(first.attempt, RouteMetrics().sample().attempt)
    }

    @Test fun lookupCutoffsUseExactDurationsAndPercentilesMergeBothProtocols() {
        val metrics = RouteMetrics()
        val ref = RouteRef(1, 2)
        val out = metrics.toPeer(ref)
        repeat(94) { out.lookup(1_000, 6) }
        repeat(4) { out.lookup(1_001, 6) }
        out.lookup(9_000, 6)
        out.lookup(101_000_000, 6)
        for (ms in listOf(5L, 20L, 100L)) {
            out.lookup(ms * 1_000_000, 17)
            out.lookup(ms * 1_000_000 + 1, 17)
        }
        metrics.fromPeer(ref).lookup(20_000_000, 17)
        val vpn = metrics.sample().vpn
        assertEquals(LookupStats(Timing(100, 2, 16), 1, 1, 1), vpn.toPeer.tcpOwner)
        assertEquals(LookupStats(Timing(6, 131072), 5, 3, 1), vpn.toPeer.udpOwner)
        assertEquals(Timing(106, 8192, 131072), vpn.toPeer.owner)
        assertEquals(LookupStats(Timing(1, 32768), 1, 0, 0), vpn.fromPeer.udpOwner)
        assertEquals(0L, vpn.fromPeer.tcpOwner.time.count)
    }

    @Test fun earlyLimitsAndFullDropsRemainDistinctWithoutChangingPeakOrTotal() {
        val meter = PacketMetrics()
        meter.queued(56)
        repeat(2) { meter.limited() }
        val early = meter.sample()
        assertEquals(56, early.peak)
        assertEquals(2L, early.overflow)
        assertEquals(2L, early.limited)
        assertEquals(0L, early.full)
        meter.queued(64)
        meter.overflow()
        val full = meter.sample()
        assertEquals(64, full.peak)
        assertEquals(3L, full.overflow)
        assertEquals(2L, full.limited)
        assertEquals(1L, full.full)
    }

    @Test fun trafficAndPeaksSurviveConcurrentSamplingAndEpochChanges() {
        val routes = RouteTable(listOf(RouteGrant(APP_DIRECT_KEY, 0, 3), RouteGrant(APP_VPN_KEY, 1, 3)))
        val ref = RouteRef(1, 2)
        val workers = Executors.newFixedThreadPool(3)
        try {
            val done = (1..3).map { worker ->
                workers.submit {
                    repeat(1000) {
                        val meter = routes.metrics.toPeer(ref)
                        meter.queued(worker)
                        meter.wrote(2001)
                        meter.lookup(2001, if (worker == 1) 6 else 17)
                        routes.count(ref, sent = 50)
                        if (it % 40 == 0) routes.metrics.sample()
                    }
                }
            }
            done.forEach { it.get(4, TimeUnit.SECONDS) }
            routes.update(ref, true)
            routes.update(RouteRef(1, 3), false)
            val now = routes.metrics.sample()
            assertEquals(3000L, now.vpn.toPeer.packets)
            assertEquals(3, now.vpn.toPeer.peak)
            assertEquals(Timing(3000, 4), now.vpn.toPeer.write)
            assertEquals(Timing(3000, 4), now.vpn.toPeer.owner)
            assertEquals(1000L, now.vpn.toPeer.tcpOwner.time.count)
            assertEquals(2000L, now.vpn.toPeer.udpOwner.time.count)
            assertEquals(0L, now.direct.toPeer.packets)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun ownedRustRepliesNeverShareStorageOrAcceptPartialPayloads() {
        val header = ByteArray(20)
        val packets = listOf(16_384, 40, 65_535).map { n ->
            ByteArray(n) { it.toByte() }.apply {
                ByteBuffer.wrap(this).put(0, 0x45).putShort(2, n.toShort())
            }
        }
        val input = DataInputStream(packets.reduce { a, b -> a + b }.inputStream())
        val read = packets.map { Frames.readOwned(input, header) }
        header.fill(0)
        for (i in packets.indices) assertArrayEquals(packets[i], read[i])
        assertEquals(-1, input.read())
        assertThrows(EOFException::class.java) {
            Frames.readOwned(DataInputStream(packets[0].copyOf(100).inputStream()), header)
        }
        for (value in listOf(0, 19)) {
            val invalid = ByteBuffer.allocate(20).put(0, 0x45).putShort(2, value.toShort()).array()
            assertThrows(IOException::class.java) { Frames.readOwned(DataInputStream(invalid.inputStream()), header) }
        }
    }
}
