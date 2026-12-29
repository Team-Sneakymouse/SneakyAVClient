package com.sneakyav.client.audio;

import com.sneakyav.client.relief.ItemTextures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoLimitTest {

    @Test
    void theButtonGoesSourceThenDownToThreeSixtyAndRoundAgain() {
        assertEquals(1080, VideoLimit.next(0));
        assertEquals(720, VideoLimit.next(1080));
        assertEquals(480, VideoLimit.next(720));
        assertEquals(360, VideoLimit.next(480));
        assertEquals(0, VideoLimit.next(360));
        assertEquals(1080, VideoLimit.next(999), "an unknown value counts as Source");
    }

    @Test
    void labelsAndUnknownValues() {
        assertEquals("Source", VideoLimit.label(0));
        assertEquals("720p", VideoLimit.label(720));
        assertEquals(0, VideoLimit.valid(999));
        assertEquals(0, VideoLimit.valid(-1));
        assertEquals(480, VideoLimit.valid(480));
    }

    @Test
    void theMessageIsVersionOneThenTheLinesBigEndian() {
        assertArrayEquals(new byte[]{1, 0, 0, 0, 0}, VideoLimit.bytes(0));
        assertArrayEquals(new byte[]{1, 0, 0, 4, 0x38}, VideoLimit.bytes(1080));
        assertArrayEquals(new byte[]{1, 0, 0, 1, 0x68}, VideoLimit.bytes(360));
    }

    @Test
    void savingKeepsTheOtherSettings(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("sneakyavclient.properties");
        Files.writeString(file, "karaoke-latency-ms=200\n");
        Config.storeMaxVideoLines(file, 480);
        Config.storeItemTextures(file, ItemTextures.Size.SMALLEST);
        String saved = Files.readString(file);
        assertTrue(saved.contains("karaoke-latency-ms=200"), saved);
        assertTrue(saved.contains("max-video-lines=480"), saved);
        assertTrue(saved.contains("item-textures=smallest"), saved);
        assertEquals(ItemTextures.Size.SMALLEST, ItemTextures.Size.of("smallest"));
        assertEquals(ItemTextures.Size.FULL, ItemTextures.Size.of("tiny"));
    }

    @Test
    void aBrokenLatencyDoesNotLoseTheVideoLimit() {
        java.util.Properties props = new java.util.Properties();
        props.setProperty("karaoke-latency-ms", "invalid");
        props.setProperty("max-video-lines", "360");
        assertEquals(360, Config.readMaxVideoLines(props));
        props.setProperty("max-video-lines", "lots");
        assertEquals(0, Config.readMaxVideoLines(props));
    }
}
