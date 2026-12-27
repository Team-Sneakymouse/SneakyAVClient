package com.sneakyav.client.video.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RateCapTest {
    @Test
    void anInterruptedTakeGivesItsBytesBack() {
        AtomicLong clock = new AtomicLong();
        RateCap cap = new RateCap(1000, clock::get);
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> cap.take(5000)); // 5 s of debt, never sent
        assertEquals(false, Thread.interrupted());
        assertEquals(0, cap.reserve(0), "no debt left for the next caller");
        assertEquals(500_000_000L, cap.reserve(500), "the next caller waits only for its own bytes");
    }
}
