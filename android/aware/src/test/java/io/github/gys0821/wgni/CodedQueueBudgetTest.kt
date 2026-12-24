package io.github.gys0821.wgni

import org.junit.Assert.assertEquals
import org.junit.Test

class CodedQueueBudgetTest {
    @Test fun coldDnsBurstCapsOnlyNewAdmissionsAndRestoresLearnedCapacity() {
        val budget = CodedQueueBudget()
        listOf(0L, 600L, 1001L).forEach(budget::dnsQuery)
        assertEquals(32 * 1024, budget.limitAt(1001))
        budget.dnsQuery(1600)
        assertEquals(8 * 1024, budget.limitAt(1600))
        budget.dnsQuery(2000)
        assertEquals(8 * 1024, budget.limitAt(3999))
        assertEquals(32 * 1024, budget.limitAt(4000))
        repeat(2) { budget.wrote(1024, 1_000) }
        repeat(3) { budget.dnsQuery(5000) }
        assertEquals(4 * 1024, budget.limitAt(5000))
        assertEquals(4 * 1024, budget.limitAt(7000))
    }

    @Test fun tracksTwoSecondsOfBulkWritesWithinBounds() {
        for (rate in listOf(1, 2, 4, 8, 16, 32)) {
            val budget = CodedQueueBudget()
            assertEquals(32 * 1024, budget.limit)
            repeat(2) { budget.wrote(rate * 1024, 1_000) }
            assertEquals((2 * rate).coerceIn(4, 32) * 1024, budget.limit)
        }
    }

    @Test fun ignoresControlsAndOneOffPausesAndReopensGradually() {
        val budget = CodedQueueBudget()
        repeat(20) { budget.wrote(40, 2_000, data = false) }
        budget.wrote(1_500, 8_000)
        assertEquals(32 * 1024, budget.limit)
        budget.wrote(1_500, 1_000)
        assertEquals(4 * 1024, budget.limit)
        fun bufferedBurst() = repeat(32) { budget.wrote(1_024, 0) }
        bufferedBurst()
        assertEquals(4 * 1024, budget.limit)
        repeat(2) { budget.wrote(1_024, 500) }
        bufferedBurst()
        assertEquals(4 * 1024, budget.limit)
        bufferedBurst()
        assertEquals(8 * 1024, budget.limit)
        repeat(8) { bufferedBurst() }
        assertEquals(32 * 1024, budget.limit)
    }

    @Test fun shortDataSurvivesControlsButRealDataSilenceResetsTheWindow() {
        val budget = CodedQueueBudget()
        budget.wrote(700, 10_000, startMs = 0)
        repeat(5) { budget.wrote(58, 1000, data = false, startMs = 10_000L + 1000 * it) }
        budget.wrote(700, 500, startMs = 15_000)
        assertEquals(32 * 1024, budget.limit)
        budget.wrote(558, 2_000, data = false, startMs = 15_500)
        budget.wrote(700, 500, startMs = 17_500)
        assertEquals(4 * 1024, budget.limit)
    }

    @Test fun mixedControlsHaveNoWeightInDataRate() {
        val budget = CodedQueueBudget()
        repeat(16) {
            budget.wrote(700, 63, startMs = it * 1063L)
            budget.wrote(58, 1000, data = false, startMs = it * 1063L + 63)
        }
        // 11,200 B in 1008 ms of DATA time. Counting ACK time would
        // incorrectly shrink this window to the minimum.
        assertEquals(32 * 1024, budget.limit)
    }

    @Test fun smallDataMustAccumulateAtLeastOneFullSample() {
        val budget = CodedQueueBudget()
        repeat(3) { budget.wrote(200, 500) }
        assertEquals(32 * 1024, budget.limit)
        budget.wrote(200, 500)
        assertEquals(4 * 1024, budget.limit)
    }
}
