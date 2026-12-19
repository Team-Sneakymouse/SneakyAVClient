package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static com.sneakyav.client.audio.VoiceTesting.play;
import static com.sneakyav.client.audio.VoiceTesting.ramp;
import static com.sneakyav.client.audio.VoiceTesting.sample;
import static com.sneakyav.client.audio.VoiceTesting.source;
import static com.sneakyav.client.audio.VoiceTesting.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class VoiceTrackTest {

    private static final int BLOCK = VoiceTrack.BLOCK;
    private static final int FILE = 20_000;
    @TempDir Path dir;
    private final float[] out = new float[BLOCK];

    private ClipStream decoded(int loopFrom) throws Exception {
        ClipStream stream = new ClipStream(play(1, FILE, loopFrom), source(ramp(dir, FILE)), 0).begin();
        streams.add(stream);
        until("decoded", () -> stream.ready(0, FILE));
        return stream;
    }

    private final java.util.List<ClipStream> streams = new java.util.ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        streams.forEach(ClipStream::close);
    }

    private static float at(long index) {
        return sample(index) / 32768f;
    }

    @Test
    void fadesAreStraightLinesToTheSample() throws Exception {
        VoiceTrack track = new VoiceTrack(decoded(-1), 1f, 500, 1000);
        track.stop(3000, 400);
        track.stop(3100, 400); // later: the first stands
        for (int from = 0; from < 3840; from += BLOCK) {
            assertTrue(track.fill(out, from, from, 1f), "at " + from);
            for (int i = 0; i < BLOCK; i++) {
                int at = from + i;
                float gain = at < 500 ? 0 : at < 1500 ? (at - 500) / 1000f : at <= 3000 ? 1 : at < 3400 ? 1 - (at - 3000) / 400f : 0;
                assertEquals(at(at) * gain, out[i], 1e-6, "at " + at);
            }
        }
        assertFalse(track.fill(out, 3840, 3840, 1f), "over");
    }

    @Test
    void levelRampsAndVolumeStepsDontJump() throws Exception {
        VoiceTrack track = new VoiceTrack(decoded(-1), 0f, 0, 0);
        track.fill(out, 0, 0, 1f);
        assertEquals(0f, out[500]);
        track.level(1f, BLOCK);
        track.fill(out, BLOCK, BLOCK, 1f);
        assertEquals(at(BLOCK + 479) * 480 / BLOCK, out[479], 1e-4);
        track.fill(out, 2 * BLOCK, 2 * BLOCK, 0.5f); // the player moved the slider
        assertEquals(at(2 * BLOCK), out[0], 1e-6);
        assertEquals(at(2 * BLOCK + 480) * 0.75f, out[480], 1e-4);
        track.fill(out, 3 * BLOCK, 3 * BLOCK, 0.5f);
        assertEquals(at(3 * BLOCK + 10) * 0.5f, out[10], 1e-6);
    }

    @Test
    void aSmallDriftIsPlayedAwayAndABigOneSkipped() throws Exception {
        ClipStream stream = decoded(0);
        VoiceTrack track = new VoiceTrack(stream, 1f, 0, 0);
        track.fill(out, 0, 0, 1f);
        assertEquals(at(BLOCK - 1), out[BLOCK - 1], 1e-6);
        // 4 ms off is left alone
        track.fill(out, BLOCK, BLOCK + 192, 1f);
        assertEquals(at(BLOCK), out[0], 1e-6);
        // 6 ms off goes away at 2 samples a block, with no jump in the sound
        int off = 288;
        long here = 2 * BLOCK;
        float last = out[BLOCK - 1];
        int blocks = 0;
        while (true) {
            track.fill(out, here, here + off, 1f);
            // the ramp goes up one step a sample (and falls where it starts over)
            for (int i = 0; i < BLOCK; i++) {
                float step = (out[i] - last) * 32768f;
                assertTrue(step > 0.5f && step < 1.5f || step < -1f, "a jump of " + step + " at block " + blocks);
                last = out[i];
            }
            here += BLOCK;
            blocks++;
            if (Math.abs(last * 32768f - sample((here - 1 + off) % FILE)) <= 50 || blocks > 200) break;
        }
        assertEquals((288 - 48) / 2, blocks, 3);
        // the other way
        track.fill(out, here, here + off - 300, 1f);
        assertEquals(1f, (out[0] - last) * 32768f, 0.6f);
        // half a second behind: skips
        track.fill(out, here, here + 24_000, 1f);
        assertEquals(at((here + 24_000) % FILE), out[0], 1e-6);
        stream.close();
    }

    @Test
    void tooEarlyWaitsInSilenceAndGoesOnAtTheRightPlace() throws Exception {
        VoiceTrack track = new VoiceTrack(decoded(-1), 1f, 0, 0);
        track.fill(out, 0, 5000, 1f);
        assertTrue(track.fill(out, BLOCK, 600, 1f), "the server's clock was set right");
        assertEquals(0f, out[100]);
        track.fill(out, 6 * BLOCK, 5000 + BLOCK, 1f);
        assertEquals(at(5000 + BLOCK), out[0], 1e-6);
    }

    @Test
    void whatIsntDecodedInTimeIsSilentAndCounted() {
        ClipStream stream = new ClipStream(play(1, FILE, -1), source(null), 0); // never run: nothing comes
        VoiceTrack track = new VoiceTrack(stream, 1f, 0, 0);
        track.fill(out, 0, 0, 1f);
        track.fill(out, BLOCK, BLOCK, 1f);
        assertEquals(0f, out[5]);
        assertEquals(2 * BLOCK, track.missing());
    }
}
