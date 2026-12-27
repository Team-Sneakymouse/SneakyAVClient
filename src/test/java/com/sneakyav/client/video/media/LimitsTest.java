package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LimitsTest {
    static VideoMessage.Manifest manifest(int w, int h, String codec) {
        return new VideoMessage.Manifest("f", codec, 30, 1, 30, 1, true, false, List.of(new VideoMessage.Rendition("s", w, h, 100)));
    }

    static VideoMessage.Screen maps(int cols, int rows, int ids) {
        return new VideoMessage.Screen(1, VideoMessage.KIND_MAPS, 0, 0, 0, 1, 0, 0, 0, 1, 0, cols, rows,
                java.util.stream.IntStream.range(0, ids).boxed().toList());
    }

    @Test
    void acceptsSaneScreensAndRefusesTheRest() {
        assertTrue(Limits.acceptable(maps(4, 2, 8), manifest(1280, 720, "AV01")));
        assertFalse(Limits.acceptable(maps(4, 2, 8), manifest(1280, 720, "VP90")));
        assertFalse(Limits.acceptable(maps(4, 2, 8), manifest(65535, 720, "AV01")));
        assertFalse(Limits.acceptable(maps(4, 2, 7), manifest(1280, 720, "AV01")));
        assertFalse(Limits.acceptable(maps(0, 2, 0), manifest(1280, 720, "AV01")));
        assertFalse(Limits.acceptable(maps(40, 1, 40), manifest(1280, 720, "AV01")));
        assertFalse(Limits.acceptable(maps(32, 32, 1024), manifest(320, 180, "AV01"))); // tiles under 16 px
        VideoMessage.Screen twice = new VideoMessage.Screen(1, VideoMessage.KIND_MAPS, 0, 0, 0, 1, 0, 0, 0, 1, 0, 2, 1, List.of(5, 5));
        assertFalse(Limits.acceptable(twice, manifest(1280, 720, "AV01"))); // one map in two tiles
        VideoMessage.Screen quad = new VideoMessage.Screen(2, VideoMessage.KIND_QUAD, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, List.of());
        assertTrue(Limits.acceptable(quad, manifest(640, 360, "AV01")));
    }

    static VideoMessage.Screen maps(int id, List<Integer> ids) {
        return new VideoMessage.Screen(id, VideoMessage.KIND_MAPS, 0, 0, 0, 1, 0, 0, 0, 1, 0, ids.size(), 1, ids);
    }
}
