package com.sneakyav.client.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClockSyncTest {
    @Test
    void lowestRoundTripWins() {
        ClockSync c = new ClockSync();
        assertFalse(c.synced());
        // server is 1_000_000 ahead; a slow sample (rtt 40, asymmetric) and a fast one (rtt 2)
        c.sample(100, 100 + 1_000_000 + 35, 140);
        c.sample(200, 200 + 1_000_000 + 1, 202);
        assertTrue(c.synced());
        assertEquals(1_000_000, c.offsetNanos());
        assertEquals(2, c.bestRttNanos());
        c.sample(300, 300 + 1_000_000 + 10, 320); // slower: ignored
        assertEquals(1_000_000, c.offsetNanos());
    }

    @Test
    void oldSamplesLeaveTheWindowSoDriftCannotBuildUp() {
        ClockSync c = new ClockSync();
        c.sample(0, 500, 2); // best ever, offset 499
        for (int i = 1; i <= ClockSync.WINDOW; i++) c.sample(i * 1000L, i * 1000L + 700 + 5, i * 1000L + 10);
        assertEquals(700, c.offsetNanos());
        assertEquals(10, c.bestRttNanos());
    }

    @Test
    void ignoresImpossibleSamplesAndResets() {
        ClockSync c = new ClockSync();
        c.sample(100, 5, 50); // received before sent
        assertFalse(c.synced());
        c.sample(0, 10, 2);
        c.reset();
        assertFalse(c.synced());
    }
}
