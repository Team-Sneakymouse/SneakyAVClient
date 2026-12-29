package com.sneakyav.client.relief;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RecentTest {
    private final List<String> freed = new ArrayList<>();
    private final Recent<String> recent = new Recent<>(100, freed::add);

    @Test
    void whatWasUsedLongestAgoGoesFirst() {
        recent.used("a", 40);
        recent.used("b", 40);
        recent.used("a", 40);
        recent.used("c", 40);
        assertEquals(List.of("b"), freed);
        assertEquals(80, recent.bytes());
    }

    @Test
    void whatIsInUseStaysEvenWhenItIsTooLargeAlone() {
        recent.used("a", 40);
        recent.used("huge", 500);
        assertEquals(List.of("a"), freed);
        recent.used("huge", 500);
        assertEquals(List.of("a"), freed);
        recent.used("b", 10);
        assertEquals(List.of("a", "huge"), freed);
        assertEquals(10, recent.bytes());
    }

    @Test
    void whatIsForgottenIsntFreedAndNoLongerCounts() {
        recent.used("a", 60);
        recent.forget("a");
        recent.forget("a");
        recent.used("b", 60);
        assertEquals(List.of(), freed);
        assertEquals(60, recent.bytes());
    }

    @Test
    void twoThatAreEqualAreStillTwo() {
        recent.used(new String("x"), 60);
        recent.used(new String("x"), 60);
        assertEquals(1, freed.size());
        assertEquals(60, recent.bytes());
    }
}
