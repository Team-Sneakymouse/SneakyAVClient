package com.sneakysoundclient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.BufferUtils;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.EXTThreadLocalContext;
import org.lwjgl.openal.SOFTHRTF;
import org.lwjgl.openal.SOFTLoopback;
import org.lwjgl.openal.SOFTOutputLimiter;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.file.Path;
import java.util.List;

import static com.sneakysoundclient.VoiceTesting.ramp;
import static com.sneakysoundclient.VoiceTesting.sample;
import static com.sneakysoundclient.VoiceTesting.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The engine through the OpenAL library the game uses, rendered to memory instead of a sound card. */
@Timeout(60)
class AlSpeakerTest {

    private static final long MS = 1_000_000L;
    @TempDir Path dir;
    private final VoiceTesting.Around around = new VoiceTesting.Around();
    private final VoiceEngine engine = new VoiceEngine(around);
    private final Object connection = new Object();
    private long device;
    private long rendered;

    @BeforeEach
    void setUp() throws Exception {
        device = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
        assertTrue(device != 0, "no loopback device");
        around.file = ramp(dir, 600_000);
        IntBuffer attributes = BufferUtils.createIntBuffer(16).put(new int[] {
                SOFTLoopback.ALC_FORMAT_CHANNELS_SOFT, SOFTLoopback.ALC_MONO_SOFT, SOFTLoopback.ALC_FORMAT_TYPE_SOFT, SOFTLoopback.ALC_FLOAT_SOFT,
                ALC10.ALC_FREQUENCY, 48_000, SOFTHRTF.ALC_HRTF_SOFT, ALC10.ALC_FALSE, SOFTOutputLimiter.ALC_OUTPUT_LIMITER_SOFT, ALC10.ALC_FALSE, 0}).flip();
        engine.welcomed(connection);
        engine.deviceOpened(() -> new AlSpeaker(device, attributes));
        engine.step();
        assertEquals("ENGINE true", around.sent.getLast());
        around.sent.clear();
    }

    @AfterEach
    void tearDown() {
        engine.unavailable("done");
        engine.step();
        ALC10.alcCloseDevice(device);
        ALC.setCapabilities(null);
    }

    /** {@code millis} of sound, the clock moving with it as a sound card's does. */
    private float[] render(int millis) {
        float[] all = new float[millis * 48];
        FloatBuffer part = BufferUtils.createFloatBuffer(240);
        for (int at = 0; at < all.length; at += 240) {
            engine.step();
            SOFTLoopback.alcRenderSamplesSOFT(device, part, 240);
            part.get(0, all, at, 240);
            rendered += 240;
            around.nanos += 5 * MS;
        }
        return all;
    }

    private void start(int id, VoiceOps.Place place, long at, int fade) throws Exception {
        engine.operations(List.of(new VoiceOps.Play(id, VoiceTesting.HASH, around.server(), 0, 600_000, 0, 48_000, 1f, "music", 1f, place)), connection);
        until("READY", () -> {
            engine.step();
            return around.sent.contains("READY " + id);
        });
        engine.operations(List.of(new VoiceOps.Start(id, at, fade)), connection);
    }

    @Test
    void startsOnTheSampleAndPlaysTheFileAsItIs() throws Exception {
        render(50);
        start(1, VoiceOps.Place.FLAT, around.server() + 100 * MS, 0);
        float[] out = render(1000);
        int first = 0;
        while (out[first] == 0f) first++;
        assertEquals(100 * 48, first, 2, "the first sample heard");
        // the timeline at the start: 100 ms in. Flat in mono is the sample itself, up to a constant gain
        float gain = out[first + 2000] * 32768f / sample(first + 2000);
        assertTrue(gain > 0.5f && gain < 1.5f, "gain " + gain);
        for (int i = first + 1000; i < out.length; i++) {
            assertEquals(sample(i) * gain, out[i] * 32768f, 2f, "at " + i);
        }
        assertEquals(List.of("READY 1", "PLAYING 1"), around.sent);
    }

    @Test
    void aVoiceFadesWithDistanceInAStraightLine() throws Exception {
        start(1, new VoiceOps.Place(VoiceOps.Place.Kind.POINT, 0, 0, -0.001, 0, 40f), around.server() + 100 * MS, 0);
        render(600);
        double near = loudness(render(200));
        for (double part : new double[] {0.25, 0.5, 0.75}) {
            engine.operations(List.of(new VoiceOps.Move(1, new VoiceOps.Place(VoiceOps.Place.Kind.POINT, 0, 0, -40 * part, 0, 40f))), connection);
            render(50);
            assertEquals(1 - part, loudness(render(200)) / near, 0.02, part + " of the way out");
        }
        engine.operations(List.of(new VoiceOps.Move(1, new VoiceOps.Place(VoiceOps.Place.Kind.POINT, 0, 0, -41, 0, 40f))), connection);
        render(50);
        assertEquals(0, loudness(render(200)), 1e-4);
    }

    /** How fast the ramp climbs, so where in the file it is doesn't matter. */
    private static double loudness(float[] out) {
        double[] steps = new double[out.length - 1];
        for (int i = 0; i < steps.length; i++) steps[i] = (out[i + 1] - out[i]) * 32768.0;
        java.util.Arrays.sort(steps);
        return steps[steps.length / 2];
    }

    @Test
    void closingMidSoundLetsGoOfEverythingAndTheDeviceStillWorks() throws Exception {
        start(1, VoiceOps.Place.FLAT, around.server() + 100 * MS, 0);
        render(300);
        engine.unavailable("a sound reload");
        engine.step();
        assertEquals(0, ALC10.alcGetError(device));
        assertTrue(around.sent.contains("ENGINE false"));
        assertEquals(0, EXTThreadLocalContext.alcGetThreadContext(), "our context is gone from this thread");
        engine.operations(List.of(new VoiceOps.Stop(1, 0, 0)), connection);
        engine.step();
        assertEquals(0, ALC10.alcGetError(device));
    }

    @Test
    void longDeviceClocksDontOverflow() {
        long year = 365L * 24 * 3600;
        assertEquals(year * 48_000, Speaker.frame(year * 1_000_000_000L));
        assertEquals(year * 1_000_000_000L, Speaker.nanos(year * 48_000));
        for (long frame = 1_000_000; frame < 1_000_100; frame++) assertEquals(frame, Speaker.frame(Speaker.nanos(frame)));
    }
}
