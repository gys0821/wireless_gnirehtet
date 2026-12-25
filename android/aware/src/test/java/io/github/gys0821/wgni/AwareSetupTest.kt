package io.github.gys0821.wgni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AwareSetupTest {
    @Test fun stagesAreAdjacentAndPathRetriesKeepTheFirstRequestTime() {
        var now = 100L
        val setup = AwareSetupTracker { now }
        setup.start()
        now = 312
        setup.requested()
        now = 400
        setup.requested()
        now = 482
        setup.ready()
        now = 783
        setup.connected()
        setup.identified()
        now = 805
        assertEquals(AwareSetup(212, 170, 301, 0, 22), setup.activated())
    }

    @Test fun missingOrOutOfOrderBoundariesDoNotPublishMeasurements() {
        var now = 100L
        val setup = AwareSetupTracker { now }
        setup.start()
        setup.requested()
        setup.ready()
        setup.connected()
        assertNull(setup.activated())
        now = 99
        setup.identified()
        assertNull(setup.activated())
    }
}
