package com.sneakysoundclient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlaybackTest {

    @AfterEach
    void tearDown() {
        Playback.stopAll();
        VoiceOutput.set(null);
    }

    @Test
    void aKaraokePlayWaitingForItsFileForwardsNoMicAndStopEndsItAtOnce(@TempDir Path dir) throws Exception {
        VoiceOutput.set(() -> frame -> { });
        SneakySoundClient.cache = new FileCache(dir, new MusicFolders(List.of()), (c, t, h) -> { });
        Playback.start(7L, "ab".repeat(32), 0L, 0L, 1f, true, "connection");
        Thread.sleep(100);
        assertEquals(1, Playback.active());
        assertNull(Playback.karaoke(), "the track isn't playing, so the mic isn't forwarded");
        Playback.stop(7L);
        long until = System.nanoTime() + 1_000_000_000L;
        while (Playback.active() > 0 && System.nanoTime() < until) Thread.sleep(5);
        assertEquals(0, Playback.active());
    }

    @Test
    void manyPlaysAtOnceDontEachGetAThread(@TempDir Path dir) throws Exception {
        VoiceOutput.set(() -> frame -> { });
        SneakySoundClient.cache = new FileCache(dir, new MusicFolders(List.of()), (c, t, h) -> { });
        int before = Thread.activeCount();
        for (long id = 0; id < 50; id++) Playback.start(id, "ab".repeat(32), 0L, 0L, 1f, false, "connection");
        assertTrue(Playback.active() <= 20, "4 playing and 16 waiting at most, the rest turned down");
        assertTrue(Thread.activeCount() - before <= 5, "a few shared threads");
    }
}
