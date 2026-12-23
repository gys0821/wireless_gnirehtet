package io.github.gys0821.wgni

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrainBudgetTest {
    @Test fun oldTrafficAndAnIncreasingQueueDoNotBuyTime() {
        val budget = DrainBudget(10)
        assertTrue(budget.canWait(50, 1000, 3000, 500))
        assertTrue(budget.canWait(4009, 1000, 3000, 1000))
        assertFalse(budget.canWait(4010, 1000, 3000, 1000))
    }

    @Test fun progressInEitherDirectionExtendsTheWaitWithinTheHardLimit() {
        val budget = DrainBudget(0)
        assertTrue(budget.canWait(0, 100, 300, 16384))
        assertTrue(budget.canWait(3000, 100, 300, 4096))
        assertTrue(budget.canWait(4160, 16524, 300, 0))
        assertTrue(budget.canWait(6999, 16524, 600, 0))
        assertFalse(budget.canWait(7000, 16524, 900, 0))
    }

    @Test fun blockedReadOfThePeersTotalIsBoundedByTheSameLimit() {
        val budget = DrainBudget(0)
        assertTrue(budget.canWait(0, 0, 0, 0))
        budget.peerDrained(5000)
        assertTrue(budget.canWait(5001, 0, 4000, 0))
        assertFalse(budget.canWait(7000, 0, 5000, 0))
    }
}
