package com.sneakyav.client.video.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WakeLimitTest {
    @Test
    void aFewBuildsAtOnceThenOnePerInterval() {
        WakeLimit w = new WakeLimit(2, 1000);
        assertTrue(w.allow(1, 0));
        assertTrue(w.allow(1, 0));
        assertFalse(w.allow(1, 0)); // a server restarting the screen over and over waits
        assertTrue(w.allow(2, 0)); // other screens aren't held up
        assertFalse(w.allow(1, 999));
        assertTrue(w.allow(1, 1999));
    }

    @Test
    void aBuildThatFailedGivesItsCountBack() {
        WakeLimit w = new WakeLimit(2, 1000);
        assertTrue(w.allow(1, 0));
        assertTrue(w.allow(1, 0));
        assertFalse(w.allow(1, 0));
        w.refund(1);
        assertTrue(w.allow(1, 0));
        assertFalse(w.allow(1, 0));
        w.refund(1);
        w.refund(1);
        w.refund(1); // never more than the burst
        assertTrue(w.allow(1, 0));
        assertTrue(w.allow(1, 0));
        assertFalse(w.allow(1, 0));
    }

    @Test
    void newIdsDontBuyMoreBuilds() {
        WakeLimit w = new WakeLimit(2, 1000);
        int allowed = 0;
        for (int id = 0; id < 200; id++) if (w.allow(id, 0)) allowed++;
        org.junit.jupiter.api.Assertions.assertEquals(8, allowed); // four bursts' worth for everyone, however many ids
        assertTrue(w.allow(500, 250)); // and it comes back four times as fast as one screen's
    }
}
