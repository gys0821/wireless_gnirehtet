package io.github.gys0821.wgni

import org.junit.Assert.*
import org.junit.Test

class ClassicQueueBudgetTest {
    @Test fun tracksHalfASecondOfCompletedPlaintextWritesWithinBounds() {
        for (rate in listOf(4_000, 16_384, 40_000, 80_000, 140_000)) {
            val budget = ClassicQueueBudget()
            assertEquals(65_535, budget.limit)
            repeat(4) { budget.wrote(rate / 4, 250) }
            assertEquals((rate / 2).coerceIn(8_192, 65_535), budget.limit)
        }
    }

    @Test fun ignoresTinyWritesAndRequiresTwoConsecutiveFasterWindowsToRecover() {
        val budget = ClassicQueueBudget()
        repeat(30) { budget.wrote(40, 5_000) }
        budget.wrote(4_096, 500)
        assertEquals(65_535, budget.limit)
        budget.wrote(4_096, 500)
        assertEquals(8_192, budget.limit)
        fun bufferedBurst() = repeat(4) { budget.wrote(16_384, 0) }
        bufferedBurst()
        assertEquals(8_192, budget.limit)
        repeat(2) { budget.wrote(8_192, 500) }
        bufferedBurst()
        assertEquals(8_192, budget.limit)
        repeat(2) { budget.wrote(16_384, 500) }
        assertEquals(16_384, budget.limit) // Both windows sustain only this rate.
        bufferedBurst()
        bufferedBurst()
        assertEquals(65_535, budget.limit)
    }

    @Test fun queueStatisticsMeasureCompletedWaitsAndKeepTheSessionPeak() {
        var now = 0L
        val metrics = QueueMetrics { now }
        assertEquals(QueueStats(limit = 100), metrics.sample(100, 0, 0))
        metrics.staged(80)
        metrics.beginWait()
        now += 1_000
        metrics.beginWait()
        now += 1_000
        assertEquals(2_000L, metrics.queueWaitMs())
        metrics.cancelWait()
        metrics.endWait()
        assertEquals(0L, metrics.queueWaitMs())
        assertEquals(0L, metrics.sample(100, 80, 0).waits)
        metrics.beginWait()
        now += 1_000
        metrics.endWait()
        metrics.staged(30)
        for (duration in 1..256) {
            metrics.beginWait()
            now += duration
            metrics.endWait()
        }
        assertEquals(QueueStats(100, 30, 80, 50, 257, 244, 254, 1_000), metrics.sample(100, 30, 50))
    }
}
