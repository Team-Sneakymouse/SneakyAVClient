package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlacementsTest {
    static VideoMessage.Screen maps(int id, List<Integer> ids) {
        return new VideoMessage.Screen(id, VideoMessage.KIND_MAPS, 0, 0, 0, 1, 0, 0, 0, 1, 0, ids.size(), 1, ids);
    }

    @Test
    void aMapBelongsToOneScreenUntilThatScreenGivesItUp() {
        Placements p = new Placements(64);
        assertEquals(Placements.Outcome.NEW, p.place(maps(1, List.of(10, 11)), 1));
        assertEquals(Placements.Outcome.NEW, p.place(maps(2, List.of(20, 21)), 1));
        assertEquals(Placements.Outcome.REFUSED, p.place(maps(3, List.of(11, 12)), 1));
        assertTrue(p.refusal.contains("screen 1"));
        assertEquals(Placements.Outcome.NEW, p.place(maps(3, List.of(12, 13)), 1));
        assertEquals(Placements.Outcome.CHANGED, p.place(maps(1, List.of(10, 14)), 1)); // its own redefinition: 11 is free now
        assertEquals(Placements.Outcome.CHANGED, p.place(maps(3, List.of(11, 12)), 1));
        assertEquals(Placements.Outcome.UNCHANGED, p.place(maps(3, List.of(11, 12)), 1));
        p.remove(2);
        assertNull(p.get(2));
        assertEquals(Placements.Outcome.NEW, p.place(maps(4, List.of(20, 21)), 1));
    }

    @Test
    void screensCantChangeFasterThanTheCapOrPastTheCount() {
        Placements p = new Placements(1000);
        int placed = 0;
        for (int i = 0; i < 200; i++) if (p.place(maps(i, List.of(i)), 1) != Placements.Outcome.REFUSED) placed++;
        assertEquals(Placements.BURST, placed);
        assertTrue(p.refusal.contains("too often"));
        long second = 1_000_000_000L;
        assertEquals(Placements.Outcome.UNCHANGED, p.place(maps(0, List.of(0)), 1)); // the same again is free
        int more = 0;
        for (int i = 200; i < 300; i++) if (p.place(maps(i, List.of(i)), 1 + second) != Placements.Outcome.REFUSED) more++;
        assertEquals(Placements.PER_SECOND, more);

        Placements few = new Placements(2);
        few.place(maps(1, List.of(1)), 1);
        few.place(maps(2, List.of(2)), 1);
        assertEquals(Placements.Outcome.REFUSED, few.place(maps(3, List.of(3)), 1));
        assertEquals(Placements.Outcome.CHANGED, few.place(maps(2, List.of(5)), 1)); // redefining one is still fine
    }
}
