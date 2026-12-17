package com.sneakysoundclient;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClockTest {

    @Test
    void usesTheArrivalStampNotWhenThePongIsHandled() {
        Clock clock = new Clock();
        // sent at 1000, server stamped 5_000_500, arrived at 2000: offset = server - midpoint = 5_000_500 - 1500
        clock.onPong(1_000, 5_000_500, 2_000);
        assertTrue(clock.isSynced());
        long now = System.nanoTime();
        assertEquals(now + 4_999_000, clock.serverNow(), 1_000_000);
    }

    @Test
    void keepsTheLowestRoundTripOfTheLastTen() {
        Clock clock = new Clock();
        clock.onPong(0, 1_000_000, 100); // rtt 100, offset 999_950
        clock.onPong(0, 9_000_000, 10_000); // rtt 10_000: slower, ignored
        long now = System.nanoTime();
        assertEquals(now + 999_950, clock.serverNow(), 1_000_000);
    }

    @Test
    void ignoresAnArrivalBeforeTheSend() {
        Clock clock = new Clock();
        clock.onPong(5_000, 1, 4_000);
        assertFalse(clock.isSynced());
    }
}
