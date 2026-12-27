package com.sneakyav.client.video.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScheduleTest {
    static final long S = 1_000_000_000L;

    @Test
    void frameDueFollowsTheServerClock() {
        Schedule s = new Schedule(10 * S, 30, 1, 30, 5, false, false);
        assertEquals(-1, s.frameAt(10 * S - 1));
        assertEquals(0, s.frameAt(10 * S));
        assertEquals(0, s.frameAt(10 * S + S / 30 - 1));
        assertEquals(1, s.frameAt(10 * S + S / 30 + 1));
        assertEquals(30, s.frameAt(11 * S));
        assertEquals(-30, s.frameAt(9 * S));
        assertEquals(11 * S, s.dueNanos(30));
        assertEquals(s.dueNanos(45), s.dueNanos(s.frameAt(s.dueNanos(45))));
    }

    @Test
    void fractionalFrameRatesDoNotDrift() {
        Schedule s = new Schedule(0, 30000, 1001, 30, 0, false, true);
        long hour = 3600 * S;
        // 29.97 fps for one hour: 107892 frames, within one frame of exact
        assertEquals(107892, s.frameAt(hour));
        long f = 107_000;
        assertEquals(f, s.frameAt(s.dueNanos(f)));
        assertEquals(f - 1, s.frameAt(s.dueNanos(f) - 1));
    }

    @Test
    void daysOfUptimeDoNotOverflow() {
        Schedule s = new Schedule(0, 60000, 1001, 60, 10, true, false);
        long tenDays = 10 * 86_400 * S;
        long f = s.frameAt(tenDays);
        assertEquals(51_788_211, f);
        assertTrue(s.dueNanos(f) <= tenDays && s.dueNanos(f + 1) > tenDays);
    }

    @Test
    void segmentsMapToFilesAndEnd() {
        Schedule once = new Schedule(0, 30, 1, 30, 5, false, false);
        assertEquals(0, once.segmentOf(29));
        assertEquals(1, once.segmentOf(30));
        assertEquals(60, once.firstFrame(2));
        assertEquals(4, once.fileIndex(4));
        assertFalse(once.ended(4));
        assertTrue(once.ended(5));

        Schedule loop = new Schedule(0, 30, 1, 30, 5, true, false);
        assertEquals(2, loop.fileIndex(7));
        assertEquals(0, loop.fileIndex(10));
        assertFalse(loop.ended(1_000_000));

        Schedule live = new Schedule(0, 30, 1, 30, 0, false, true);
        assertEquals(123, live.fileIndex(123));
        assertFalse(live.ended(123));
    }
}
