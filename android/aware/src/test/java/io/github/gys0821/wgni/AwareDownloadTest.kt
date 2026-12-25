package io.github.gys0821.wgni

import org.junit.Assert.*
import org.junit.Test

class AwareDownloadTest {
    @Test fun onlyPayloadAdvancesTotalsAndEachMilestoneIsPublishedOnce() {
        val start = AwareDownloadTracker(500)
        start.record(0, 501)
        assertNull(start.sample)
        start.record(16 * 1024 - 1, 510)
        val first = start.sample
        assertEquals(AwareDownload(10), first)
        start.record(1, 511)
        assertEquals(AwareDownload(10, 1), start.sample)
        repeat(7) { start.record(16 * 1024, 525) }
        assertEquals(AwareDownload(10, 1, 15), start.sample)
        repeat(8) { start.record(16 * 1024, 541) }
        val complete = start.sample
        assertEquals(AwareDownload(10, 1, 15, 31), complete)
        start.record(4096, 19_000)
        assertSame(complete, start.sample)
        assertEquals(AwareDownload(10), first)
    }

    @Test fun firstBodyCanCrossFirstMarkAndZeroIsARealMeasurement() {
        val start = AwareDownloadTracker(600)
        start.record(19_000, 600)
        assertEquals(AwareDownload(0, 0), start.sample)
        val next = AwareDownloadTracker(601)
        assertNull(next.sample)
    }
}
