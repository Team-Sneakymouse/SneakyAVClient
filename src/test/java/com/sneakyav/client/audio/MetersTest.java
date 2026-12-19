package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetersTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void theScaleIsInDecibelsSoQuietSoundsShow() {
        assertEquals(1, Meters.fraction(0));
        assertEquals(1, Meters.fraction(6));
        assertEquals(0.5, Meters.fraction(-30), 1e-9);
        assertEquals(0, Meters.fraction(-60));
        assertEquals(0, Meters.fraction(Double.NEGATIVE_INFINITY));
        Meters meters = new Meters();
        meters.add("a", 0.5, 0);
        meters.add("b", 0.25, 0);
        assertEquals(1 - 6.02 / 60, meters.level("a", 0), 1e-3);
        assertEquals(1 - 12.04 / 60, meters.level("b", 0), 1e-3);
    }

    @Test
    void soundsTogetherAddTheirPower() {
        assertEquals(0, Meters.combined(new double[0]));
        assertEquals(0, Meters.combined(new double[] {0, 0}));
        assertEquals(0.5, Meters.combined(new double[] {0.5, 0}), 1e-9);
        assertEquals(0.5 + 3.01 / 60, Meters.combined(new double[] {0.5, 0.5}), 1e-3);
        assertEquals(1, Meters.combined(new double[] {1, 1}));
    }

    @Test
    void itRisesAtOnceAndFallsSteadilyWhenItReachesTheEar() {
        Meters meters = new Meters();
        meters.add("a", 1, SECOND);
        assertEquals(0, meters.level("a", SECOND - 1), "still in a buffer");
        assertEquals(1, meters.level("a", SECOND));
        assertEquals(1 - Meters.FALL_DB_PER_SECOND / 2 / 60, meters.level("a", SECOND * 3 / 2), 1e-9);
        meters.add("a", 0.001, SECOND * 3 / 2); // quieter than where it has got to: doesn't pull it down
        assertEquals(1 - Meters.FALL_DB_PER_SECOND / 2 / 60, meters.level("a", SECOND * 3 / 2), 1e-9);
        assertEquals(0, meters.level("a", SECOND * 4));
    }

    @Test
    void aRowStaysHeardForAWhileAndASoundTurnedOffStillCounts() {
        Meters meters = new Meters();
        assertFalse(meters.heard("a", 0));
        meters.add("a", 0, 0);
        assertTrue(meters.heard("a", 0));
        assertEquals(0, meters.level("a", 0), "muted: nothing on the meter");
        assertTrue(meters.heard("a", Meters.HOLD_NANOS - 1));
        assertFalse(meters.heard("a", Meters.HOLD_NANOS));
    }

    @Test
    void whatIsNotANumberIsIgnoredAndTheMeterGoesOn() {
        Meters meters = new Meters();
        for (double odd : new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) meters.add("a", odd, 0);
        assertFalse(meters.heard("a", 0));
        meters.add("a", 1, 0);
        meters.add("a", Double.NaN, 1);
        assertEquals(1, meters.level("a", 0));
    }

    @Test
    void clearingForgetsWhatWasReportedAndOldRowsAreDropped() {
        Meters meters = new Meters();
        meters.add("a", 1, 0);
        assertTrue(meters.heard("a", 0));
        meters.add("b", 1, 0); // not taken yet
        meters.clear();
        assertFalse(meters.heard("a", 0));
        assertFalse(meters.heard("b", 0));
        meters.add("c", 1, 0);
        meters.tick(0);
        assertEquals(1, meters.size());
        meters.tick(Meters.HOLD_NANOS);
        assertEquals(0, meters.size());
    }

    @Test
    void reportsNobodyTakesAreDroppedPastALimit() {
        Meters meters = new Meters();
        for (int i = 0; i < Meters.MOST_WAITING; i++) meters.add("a", 1, 0);
        meters.add("late", 1, 0);
        assertFalse(meters.heard("late", 0));
        meters.add("late", 1, 0); // taken now, so there is room again
        assertTrue(meters.heard("late", 0));
    }
}
