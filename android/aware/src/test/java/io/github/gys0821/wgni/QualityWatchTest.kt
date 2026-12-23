package io.github.gys0821.wgni

import org.junit.Assert.*
import org.junit.Test

class QualityWatchTest {
    private val watch = QualityWatch()

    @Test fun quietLinksAndFilteredPacketsDoNotImplyPacketLoss() {
        for (n in 0L..12L) {
            assertTrue(watch.update(n * 5000, true, TrafficSample(filtered = n, peerAgeMs = 19000), null).isEmpty())
        }
    }

    @Test fun continuousOneWayTrafficOnlyWarnsOnBAndRecoversOnIncomingData() {
        for (receiver in listOf(true, false)) {
            val tracker = QualityWatch()
            fun sample(time: Long, sent: Long, received: Long = 0) =
                tracker.update(time, receiver, TrafficSample(sent, received), null)
            assertTrue(sample(0, 0).isEmpty())
            assertTrue(sample(5000, 100).isEmpty())
            assertTrue(sample(9900, 200).isEmpty())
            assertTrue(sample(10000, 200).isEmpty())
            val result = sample(15000, 300)
            assertEquals(if (receiver) listOf(LogEvent.DATA_STALL) else emptyList(), result)
            assertTrue(sample(20000, 300).isEmpty())
            val recovery = sample(25000, 300, 100)
            assertEquals(if (receiver) listOf(LogEvent.FLOW_RESUMED) else emptyList(), recovery)
        }
    }

    @Test fun onlySuccessfulNetworkDeliveryEndsAReceiverDataStall() {
        fun sample(n: Long) = TrafficSample(sent = n * 100, tunDelivered = 0)
        for (n in 0L..2L) watch.update(n * 5_000, true, sample(n), null)
        assertEquals(listOf(LogEvent.DATA_STALL), watch.update(15_000, true, sample(3), null))
        val refused = sample(4).copy(received = 120, dropped = 1, tunTcpDropped = 1)
        assertEquals(listOf(LogEvent.VPN_DROP), watch.update(20_000, true, refused, null))
        // A local DNS cache hit resets the age of the last TUN write only.
        assertTrue(watch.update(25_000, true, refused.copy(tunAgeMs = 0), null).isEmpty())
        val delivered = refused.copy(received = 240, tunDelivered = 120)
        assertEquals(listOf(LogEvent.FLOW_RESUMED), watch.update(30_000, true, delivered, null))
    }

    @Test fun aLongPauseOrIsolatedUploadDoesNotCountAsSustainedActivity() {
        for ((time, bytes) in listOf(0L to 0L, 5000L to 10L, 10000L to 10L, 15000L to 20L, 35000L to 30L)) {
            assertTrue(watch.update(time, true, TrafficSample(sent = bytes), null).isEmpty())
        }
    }

    @Test fun blockedWriterAndPeerSilenceAreIndependentAndLoggedOnce() {
        fun sample(time: Long, blocked: Long, age: Long) =
            watch.update(time, false, TrafficSample(writeMs = blocked, peerAgeMs = age), null)
        assertTrue(sample(0, 4999, 24000).isEmpty())
        assertEquals(listOf(LogEvent.WRITE_STALL), sample(5000, 5000, 29000))
        assertEquals(listOf(LogEvent.PEER_SLOW), sample(6000, 6000, 30000))
        assertTrue(sample(10000, 0, 34000).isEmpty())
        assertEquals(listOf(LogEvent.FLOW_RESUMED), sample(15000, 0, 20))
        assertTrue(sample(20000, 0, 5020).isEmpty())
    }

    @Test fun queueAndRelayWatchOnlyInProgressOperationsAndClearTogether() {
        for (coded in listOf(false, true)) {
            val tracker = QualityWatch(coded)
            val limit = if (coded) 10_000L else 5_000L
            fun sample(queue: Long, relay: Long, receiver: Boolean = false) =
                tracker.update(0, receiver, TrafficSample(queueWaitMs = queue, relayWriteMs = relay,
                    queue = QueueStats(waits = 1, p95Ms = 30_000, p99Ms = 30_000, maxMs = 30_000),
                    tunAgeMs = 120_000), null)
            assertTrue(sample(limit - 1, limit - 1).isEmpty())
            assertEquals(listOf(LogEvent.QUEUE_STALL), sample(limit, limit, receiver = true))
            assertEquals(listOf(LogEvent.RELAY_WRITE_STALL), sample(limit, limit))
            assertTrue(sample(limit + 1, limit + 1).isEmpty())
            assertTrue(sample(0, limit + 2).isEmpty())
            assertEquals(listOf(LogEvent.FLOW_RESUMED), sample(0, 0))
            assertTrue(sample(0, 0).isEmpty())
        }
    }

    @Test fun recentRatesUseElapsedTimeAndExpireAfterSleep() {
        watch.update(1000, true, TrafficSample(100, 500), null)
        assertNull(watch.recentRate(1000))
        watch.update(7000, true, TrafficSample(700, 1700), null)
        assertEquals(TransferRate(100, 200), watch.recentRate(7000))
        assertNull(watch.recentRate(22000))
        watch.update(22000, true, TrafficSample(720, 1750), null)
        assertNull(watch.recentRate(22000))
    }

    @Test fun dropAndDnsBurstsAreCoalescedUntilThirtySecondsOfQuiet() {
        fun count(time: Long, errors: Int) =
            watch.update(time, true, TrafficSample(dropped = errors.toLong()), DnsSample(errors = errors))
        val expected = listOf(LogEvent.VPN_DROP, LogEvent.DNS_ERROR)
        assertEquals(expected, count(0, 1))
        assertTrue(count(20000, 12).isEmpty())
        assertTrue(count(40000, 15).isEmpty())
        assertTrue(count(65000, 15).isEmpty())
        assertEquals(expected, count(70000, 16))
    }
}
