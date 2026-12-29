package com.sneakyav.client.audio;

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

import static com.sneakyav.client.audio.VoiceTesting.ramp;
import static com.sneakyav.client.audio.VoiceTesting.sample;
import static com.sneakyav.client.audio.VoiceTesting.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    private IntBuffer attributes;
    private long rendered;

    @BeforeEach
    void setUp() throws Exception {
        device = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
        assertTrue(device != 0, "no loopback device");
        around.file = ramp(dir, 600_000);
        attributes = BufferUtils.createIntBuffer(16).put(new int[] {
                SOFTLoopback.ALC_FORMAT_CHANNELS_SOFT, SOFTLoopback.ALC_MONO_SOFT, SOFTLoopback.ALC_FORMAT_TYPE_SOFT, SOFTLoopback.ALC_FLOAT_SOFT,
                ALC10.ALC_FREQUENCY, 48_000, SOFTHRTF.ALC_HRTF_SOFT, ALC10.ALC_FALSE, SOFTOutputLimiter.ALC_OUTPUT_LIMITER_SOFT, ALC10.ALC_FALSE, 0}).flip();
        around.opener = () -> new AlSpeaker(device, AudioType.NORMAL, attributes, EXTThreadLocalContext::alcSetThreadContext);
        engine.welcomed(connection);
        engine.step();
        assertEquals("ENGINE true", around.sent.getLast());
        around.sent.clear();
    }

    @AfterEach
    void tearDown() {
        engine.disconnected();
        engine.step();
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

    @Test
    void aLargeRoomRingsOnAndAFieldDoesnt() {
        engine.disconnected();
        engine.step(); // the engine let go of its device: this one is for the test alone
        device = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
        try (AlSpeaker speaker = new AlSpeaker(device, AudioType.NORMAL, attributes, EXTThreadLocalContext::alcSetThreadContext)) {
            double none = after(speaker, Speaker.Room.NONE, 1), small = after(speaker, new Speaker.Room(0.6f, 0.2f), 1);
            double large = after(speaker, new Speaker.Room(2.5f, 0.35f), 1), far = after(speaker, new Speaker.Room(2.5f, 0.35f), 0.1f);
            assertEquals(0, none, 1e-6);
            assertTrue(large > 0.001 && small < large / 3 && far < large / 5 && far > 0, small + " " + large + " " + far);
            assertEquals(0, after(speaker, Speaker.Room.NONE, 1), 1e-6);
        }
    }

    /** How loud it still is 0.3 to 0.6 s after a burst of noise at 0.25. */
    private double after(AlSpeaker speaker, Speaker.Room room, float echo) {
        speaker.room(room);
        try (Speaker.Voice voice = speaker.open()) {
            voice.at(0, 0, -1, 40);
            voice.echo(echo);
            java.util.Random random = new java.util.Random(1);
            for (int i = 0; i < 5; i++) {
                float[] block = new float[VoiceTrack.BLOCK];
                for (int n = 0; n < block.length; n++) block[n] = (random.nextFloat() - 0.5f) / 2;
                voice.queue(block);
            }
            voice.start(Speaker.frame(speaker.nanos()));
            FloatBuffer part = BufferUtils.createFloatBuffer(4800);
            double sum = 0;
            for (int i = 0; i < 7; i++) {
                SOFTLoopback.alcRenderSamplesSOFT(device, part, 4800);
                if (i >= 4) for (int n = 0; n < 4800; n++) sum += part.get(n) * part.get(n);
            }
            speaker.room(Speaker.Room.NONE);
            for (int i = 0; i < 40; i++) SOFTLoopback.alcRenderSamplesSOFT(device, part, 4800); // what rings dies away
            return Math.sqrt(sum / 14_400);
        }
    }

    /** How fast the ramp climbs, so where in the file it is doesn't matter. */
    private static double loudness(float[] out) {
        double[] steps = new double[out.length - 1];
        for (int i = 0; i < steps.length; i++) steps[i] = (out[i + 1] - out[i]) * 32768.0;
        java.util.Arrays.sort(steps);
        return steps[steps.length / 2];
    }

    @Test
    void aStopIsHeardWithinTenMillisecondsThoughMoreIsQueued() throws Exception {
        start(1, new VoiceOps.Place(VoiceOps.Place.Kind.POINT, 0, 0, -0.001, 0, 40f), around.server() + 100 * MS, 0);
        render(600);
        double full = loudness(render(50));
        engine.operations(List.of(new VoiceOps.Stop(1, around.server() + 50 * MS, 100)), connection);
        float[] out = render(200);
        for (int ms = 0; ms < 195; ms += 5) {
            double is = loudness(java.util.Arrays.copyOfRange(out, ms * 48, (ms + 5) * 48)) / full;
            double low = Math.clamp(1 - (ms + 2.5 + 10 - 50) / 100, 0, 1);
            double high = Math.clamp(1 - (ms + 2.5 - 10 - 50) / 100, 0, 1);
            assertTrue(is >= low - 0.02 && is <= high + 0.02, is + " at " + ms + " ms");
        }
        assertEquals(0, loudness(render(50)), 1e-4);
    }

    @Test
    void closingMidSoundLetsGoOfEverything() throws Exception {
        start(1, VoiceOps.Place.FLAT, around.server() + 100 * MS, 0);
        render(300);
        around.sent.clear();
        around.device = null;
        around.nanos += 1100 * MS;
        engine.step();
        assertEquals(List.of("ENGINE false"), around.sent);
        assertEquals(0, EXTThreadLocalContext.alcGetThreadContext(), "our context is gone from this thread");
        engine.operations(List.of(new VoiceOps.Stop(1, 0, 0)), connection);
        engine.step();
    }

    @Test
    void withoutAContextOfItsOwnItTouchesNothingOfMinecrafts() {
        long theirs = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
        long context = ALC10.alcCreateContext(theirs, attributes);
        assertTrue(ALC10.alcMakeContextCurrent(context));
        engine.disconnected();
        engine.step(); // lets go of this thread's
        try {
            long ours = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> new AlSpeaker(ours, AudioType.NORMAL, attributes, c -> false));
            assertTrue(e.getMessage().contains("context of its own"), e.getMessage());
            org.lwjgl.openal.AL.setCurrentThread(org.lwjgl.openal.AL.createCapabilities(ALC.createCapabilities(theirs)));
            assertEquals(context, ALC10.alcGetCurrentContext());
            assertEquals(org.lwjgl.openal.AL11.AL_INVERSE_DISTANCE_CLAMPED, org.lwjgl.openal.AL11.alGetInteger(org.lwjgl.openal.AL11.AL_DISTANCE_MODEL),
                    "Minecraft's distance model is as it was");
        } finally {
            org.lwjgl.openal.AL.setCurrentThread(null);
            ALC10.alcMakeContextCurrent(0);
            ALC10.alcDestroyContext(context);
            ALC10.alcCloseDevice(theirs);
            ALC.setCapabilities(null);
        }
    }

    @Test
    void aContextThatCantBeClearedIsKeptUntilItCanBe() {
        engine.disconnected();
        engine.step();
        boolean[] works = {false};
        java.util.function.LongPredicate setContext = c -> (c != 0 || works[0]) && EXTThreadLocalContext.alcSetThreadContext(c);
        for (boolean setUp : new boolean[] {true, false}) { // closed after it worked, or made and then no use
            works[0] = false;
            long ours = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
            if (setUp) {
                new AlSpeaker(ours, AudioType.NORMAL, attributes, setContext).close();
            } else {
                assertThrows(IllegalStateException.class, () -> new AlSpeaker(ours, AudioType.NORMAL, attributes, c -> {
                    boolean done = setContext.test(c);
                    if (c != 0) { // an error the setting up finds
                        org.lwjgl.openal.AL.setCurrentThread(org.lwjgl.openal.AL.createCapabilities(ALC.createCapabilities(ours)));
                        org.lwjgl.openal.AL10.alDistanceModel(-1);
                    }
                    return done;
                }));
            }
            assertTrue(EXTThreadLocalContext.alcGetThreadContext() != 0, "still this thread's");
            assertFalse(AlSpeaker.freed());
            assertTrue(assertThrows(IllegalStateException.class, () -> AlSpeaker.open("", AudioType.NORMAL)).getMessage().contains("let go"), "no other device meanwhile");
            works[0] = true;
            assertTrue(AlSpeaker.freed());
            assertEquals(0, EXTThreadLocalContext.alcGetThreadContext());
            assertTrue(AlSpeaker.freed(), "once");
        }
    }

    @Test
    void longDeviceClocksDontOverflow() {
        long year = 365L * 24 * 3600;
        assertEquals(year * 48_000, Speaker.frame(year * 1_000_000_000L));
        assertEquals(year * 1_000_000_000L, Speaker.nanos(year * 48_000));
        for (long frame = 1_000_000; frame < 1_000_100; frame++) assertEquals(frame, Speaker.frame(Speaker.nanos(frame)));
    }
}
