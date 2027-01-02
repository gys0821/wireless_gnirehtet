package io.github.gys0821.wgni.relay;

import org.junit.Test;

import static org.junit.Assert.*;

public class AwareWindowTest {
    private static final int ONE = 60 * 1024, MANY = 32 * 1024;

    @Test public void busyConnectionCanEarnBackBandwidthWithIdleNeighbors() {
        AwareWindow busy = new AwareWindow();
        AwareWindow idle = new AwareWindow();
        assertEquals(ONE, busy.limit(ONE));
        assertEquals(MANY, busy.limit(MANY));
        busy.acknowledged(MANY - 1);
        assertEquals(MANY, busy.limit(MANY));
        busy.acknowledged(0);
        assertEquals(MANY, busy.limit(MANY));
        busy.acknowledged(1);
        assertEquals(MANY + 1460, busy.limit(MANY));
        for (int n = 0; n < 40; n++) busy.acknowledged(busy.limit(MANY));
        assertEquals(65535, busy.limit(MANY));
        assertEquals(65535, busy.limit(ONE));
        assertEquals(MANY, idle.limit(MANY));
        assertEquals(0, busy.limit(0));
    }

    @Test public void recoveryPersistsAcrossPausesAndFlowCountChanges() {
        AwareWindow w = new AwareWindow();
        assertEquals(MANY, w.limit(MANY));
        w.acknowledged(MANY - 1);
        assertEquals(0, w.limit(0));
        w.loss();
        assertEquals(MANY / 2, w.limit(ONE));
        w.acknowledged(1);
        assertEquals(MANY / 2, w.limit(MANY));
        w.acknowledged(MANY / 2 - 1);
        assertEquals(MANY / 2 + 1460, w.limit(MANY));
        for (int i = 0; i < 12; i++) {
            w.loss();
            assertTrue(w.limit(ONE) >= 4 * 1460);
        }
        assertEquals(4 * 1460, w.limit(MANY));
        for (int n = 0; n < 50; n++) w.acknowledged(w.limit(MANY));
        assertEquals(65535, w.limit(MANY));
    }
}
