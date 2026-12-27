package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class LodTest {
    static final List<VideoMessage.Rendition> RS = List.of(new VideoMessage.Rendition("s360", 640, 360, 400),
            new VideoMessage.Rendition("s720", 1280, 720, 1200), new VideoMessage.Rendition("s1080", 1920, 1080, 2500));

    @Test
    void picksTheSmallestThatCoversTheScreen() {
        assertEquals("s360", new Lod().choose(RS, 100, 10, true, 0));
        assertEquals("s720", new Lod().choose(RS, 500, 10, true, 0));
        assertEquals("s1080", new Lod().choose(RS, 900, 10, true, 0));
        assertEquals("s1080", new Lod().choose(RS, 4000, 1, true, 0));
    }

    @Test
    void hysteresisKeepsTheCurrentNearABoundary() {
        Lod lod = new Lod();
        assertEquals("s720", lod.choose(RS, 400, 10, true, 0));
        assertEquals("s720", lod.choose(RS, 350, 10, true, 0)); // 360 would just fit: stay
        assertEquals("s360", lod.choose(RS, 250, 10, true, 0)); // clearly fits: go down
        assertEquals("s360", lod.choose(RS, 400, 10, true, 0)); // just over 360: stay
        assertEquals("s720", lod.choose(RS, 500, 10, true, 0)); // clearly over: go up
    }

    @Test
    void pausesFarAwayOrOffScreenForASecond() {
        Lod lod = new Lod();
        assertEquals("s360", lod.choose(RS, 50, 20, true, 0));
        assertNull(lod.choose(RS, 5, 120, true, 10));
        assertEquals("s360", lod.choose(RS, 50, 20, true, 20));
        assertEquals("s360", lod.choose(RS, 50, 20, false, 1000));
        assertEquals("s360", lod.choose(RS, 50, 20, false, 1900));
        assertNull(lod.choose(RS, 50, 20, false, 2100));
    }

    @Test
    void projectedHeight() {
        // 2 blocks tall, 10 blocks away, 70 deg fov, 1080 px viewport: about 154 px
        assertEquals(154.2, Lod.projectedPx(2, 10, 70, 1080), 0.5);
    }

    @Test
    void pausedForDistanceResumesOnlyWellInside() {
        Lod lod = new Lod();
        List<VideoMessage.Rendition> rs = List.of(new VideoMessage.Rendition("s360", 640, 360, 400));
        assertEquals("s360", lod.choose(rs, 50, 92, true, 0)); // first sight inside the limit: plays
        assertNull(lod.choose(rs, 50, 97, true, 10));
        assertNull(lod.choose(rs, 50, 95, true, 20)); // back just inside: still paused
        assertNull(lod.choose(rs, 50, 89, true, 30));
        assertEquals("s360", lod.choose(rs, 50, 87, true, 40));
        assertEquals("s360", lod.choose(rs, 50, 95, true, 50)); // and keeps playing up to the limit
    }

    @Test
    void theBoundariesThemselves() {
        Lod lod = new Lod();
        List<VideoMessage.Rendition> rs = List.of(new VideoMessage.Rendition("s360", 640, 360, 400));
        assertEquals("s360", lod.choose(rs, 50, 95.99, true, 0));
        assertNull(lod.choose(rs, 50, 96, true, 10)); // 96 pauses
        assertNull(lod.choose(rs, 50, 88, true, 20)); // 88 doesn't resume
        assertEquals("s360", lod.choose(rs, 50, 87.99, true, 30)); // below 88 does
    }

    @Test
    void farAwayPausesAtOnceEvenOffScreen() {
        Lod lod = new Lod();
        assertEquals("s360", lod.choose(RS, 100, 10, true, 0));
        assertEquals(null, lod.choose(RS, 100, 200, false, 1)); // behind the player and far: no second of grace
    }
}
