package com.sneakyav.client.voice;

import com.sneakyav.client.audio.AudioType;
import com.sneakyav.client.audio.Speaker;
import com.sneakyav.protocol.VoicePacket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** Playback on a device that plays a block every 20 ms, like a real one. */
class VoicePlayerTest {
    private final List<Sound> voices = new CopyOnWriteArrayList<>();
    private volatile int free = 1000;
    private volatile float volume = 1, master = 1;

    private final class Sound implements Speaker.Voice {
        volatile boolean closed, flat;
        volatile int queued, blocks;
        volatile float gain = 1, peak;
        private long startedAt = -1;
        private int startedBlocks;

        /** Blocks played and not taken off yet stay in the queue, as with OpenAL. */
        private int played() {
            return startedAt < 0 ? 0 : (int) Math.min(queued, (System.nanoTime() - startedAt) / 20_000_000 - startedBlocks);
        }

        public void flat() { flat = true; }
        public void at(double x, double y, double z, float range) { }

        public synchronized int room() {
            int p = played();
            queued -= p;
            startedBlocks += p;
            return 6 - queued;
        }

        public synchronized void queue(float[] block) {
            assertTrue(queued < 6, "queued with no room");
            queued++;
            blocks++;
            for (float s : block) peak = Math.max(peak, Math.abs(s));
        }

        public synchronized void start(long frame) {
            startedAt = System.nanoTime();
            startedBlocks = 0;
        }

        public void gain(float gain) { this.gain = gain; }
        public boolean started() { return startedAt >= 0; }
        public synchronized boolean dry() { return startedAt >= 0 && played() >= queued; }

        public void close() {
            assertFalse(closed, "closed twice");
            closed = true;
            free++;
        }
    }

    private final VoicePlayer player = new VoicePlayer(new VoicePlayer.Surroundings() {
        public float[] ears() { return new float[]{0, 0, 0, 0, 0, 1, 0, 1, 0}; }
        public String device() { return ""; }
        public AudioType audioType() { return AudioType.NORMAL; }
        public float master() { return master; }
        public float volume(int speaker) { return volume; }

        public Speaker open(String device, AudioType type) {
            return new Speaker() {
                public long nanos() { return System.nanoTime(); }
                public boolean connected() { return true; }
                public void listener(float[] pose) { }
                public void close() { }

                public Speaker.Voice open() {
                    if (free <= 0) return null;
                    free--;
                    Sound v = new Sound();
                    voices.add(v);
                    return v;
                }
            };
        }
    });

    @AfterEach
    void tearDown() {
        player.close();
    }

    private static void await(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 300 && !what.getAsBoolean(); i++) Thread.sleep(10);
        assertTrue(what.getAsBoolean());
    }

    private static List<VoicePacket.Entry> talk(int speaker, int from, int frames) {
        List<VoicePacket.Entry> out = new ArrayList<>();
        MicChain chain = new MicChain(m -> { if (m.opus().length > 0) out.add(VoicePacket.Entry.flat(speaker, 0, from + m.seq(), m.opus())); });
        for (int i = 0; i < frames; i++) chain.frame(new short[960], true, 0, 0);
        return out;
    }

    @Test
    void anotherSessionsVoicesStopAndItsLateOnesArentPlayed() throws Exception {
        player.session(1);
        player.heard(1, talk(7, 0, 20));
        await(() -> !voices.isEmpty() && voices.getFirst().blocks > 0);
        player.session(2);
        await(() -> voices.getFirst().closed);
        player.heard(1, talk(7, 20, 20));
        Thread.sleep(100);
        assertEquals(1, voices.size());
        player.heard(2, talk(7, 0, 20));
        await(() -> voices.size() == 2 && voices.get(1).blocks > 8);
    }

    @Test
    void someoneTurnedUpIsLouderEvenWhereTheDeviceStopsAtFull() throws Exception {
        List<VoicePacket.Entry> hum = new ArrayList<>();
        MicChain chain = new MicChain(m -> hum.add(VoicePacket.Entry.flat(7, 0, m.seq(), m.opus())));
        short[] frame = new short[960];
        for (int i = 0; i < frame.length; i++) frame[i] = (short) (3000 * Math.sin(2 * Math.PI * 250 * i / 48_000));
        for (int i = 0; i < 20; i++) chain.frame(frame, true, 0, 0);
        float[] peaks = new float[4];
        for (int i = 0; i < 4; i++) {
            volume = new float[]{0.5f, 1, 2, 2}[i];
            master = i == 3 ? 0.25f : 1;
            player.session(i + 1);
            player.heard(i + 1, hum);
            int n = i;
            await(() -> voices.size() > n && voices.get(n).blocks > 8);
            assertTrue(player.level(7) > -30 && player.level(7) < -10, "before any volume: " + player.level(7));
            await(() -> voices.size() > n && voices.get(n).blocks > 15);
            assertEquals(Math.min(1, volume * master), voices.get(n).gain);
            peaks[i] = voices.get(n).peak;
        }
        assertEquals(peaks[0], peaks[1], 0.01);
        assertEquals(2, peaks[2] / peaks[1], 0.2);
        assertEquals(peaks[1], peaks[3], 0.01, "Master takes off more than the player adds: nothing is turned up");
        assertEquals(Level.SILENT, player.level(8));
    }

    @Test
    void theMeterKnowsHowFarAShoutCarries() throws Exception {
        player.session(1);
        List<VoicePacket.Entry> shout = new ArrayList<>();
        for (VoicePacket.Entry e : talk(7, 0, 20)) shout.add(new VoicePacket.Entry(7, VoicePacket.SHOUT, false, e.seq(), 28, 0, 0, 21, e.opus()));
        player.heard(1, shout);
        player.heard(1, talk(8, 0, 20));
        await(() -> player.nearness(7) > 0 && player.nearness(8) > 0);
        assertEquals(0.25, player.nearness(7), 0.001);
        assertEquals(1, player.nearness(8), "a call");
    }

    @Test
    void aServerCantFillTheDeviceOrTheMemory() throws Exception {
        player.session(1);
        List<VoicePacket.Entry> crowd = new ArrayList<>();
        for (int i = 0; i < 1000; i++) crowd.add(VoicePacket.Entry.flat(i, 0, 0, new byte[]{1}));
        for (int i = 0; i < 20; i++) player.heard(1, crowd);
        Thread.sleep(300);
        assertEquals(VoicePlayer.MOST_SPEAKERS, voices.size());
    }

    @Test
    void theTestIsPlayedWholeAndStopsWhenTold() throws Exception {
        AtomicBoolean done = new AtomicBoolean();
        player.playBack(Collections.nCopies(20, new short[960]), () -> done.set(true));
        await(done::get);
        assertEquals(20, voices.getFirst().blocks);
        assertTrue(voices.getFirst().closed);

        player.playBack(Collections.nCopies(500, new short[960]), () -> fail("stopped, not done"));
        await(() -> voices.size() == 2);
        player.stopPlayBack();
        await(() -> voices.get(1).closed);

        player.playBack(Collections.nCopies(500, new short[960]), () -> { });
        await(() -> voices.size() == 3);
        done.set(false);
        player.playBack(Collections.nCopies(2, new short[960]), () -> done.set(true)); // another one takes its place
        await(done::get);
        assertTrue(voices.get(2).closed);
        assertEquals(1000, free);
    }

    @Test
    void theMicrophoneTestFollowsMasterWhileItPlays() throws Exception {
        master = 0.5f;
        player.playBack(Collections.nCopies(500, new short[960]), () -> { });
        await(() -> !voices.isEmpty() && voices.getFirst().gain == 0.5f);
        master = 0;
        await(() -> voices.getFirst().gain == 0);
    }

    @Test
    void withNoVoiceFreeTheTestStillEnds() throws Exception {
        free = 0;
        AtomicBoolean done = new AtomicBoolean();
        player.playBack(Collections.nCopies(2, new short[960]), () -> done.set(true));
        await(done::get);
    }
}
