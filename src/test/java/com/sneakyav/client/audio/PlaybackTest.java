package com.sneakyav.client.audio;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlaybackTest {

    private static final long SECOND = 1_000_000_000L;
    /** STARTED, FAILED and VOCAL sent, as "STARTED 7", "FAILED 7 reason" or "VOCAL 7 trackSample". */
    private final List<String> sent = new CopyOnWriteArrayList<>();

    @TempDir Path dir;
    /** The client thread the test sender stands in for. */
    private java.util.concurrent.ExecutorService client;

    @BeforeEach
    void setUp() {
        VoiceOutput.set(slot -> frame -> { });
        AudioModule.cache = new FileCache(dir, new MusicFolders(List.of()), (c, t, h) -> { });
        // as the game's client thread: later, in order, and the condition is asked only then
        client = java.util.concurrent.Executors.newSingleThreadExecutor();
        Playback.send = (connection, bytes, still) -> client.execute(() -> {
            if (!still.getAsBoolean()) return;
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                int type = in.readUnsignedByte();
                long playId = in.readLong();
                sent.add(type == AudioModule.STARTED ? "STARTED " + playId
                        : type == AudioModule.VOCAL ? "VOCAL " + playId + " " + in.readLong()
                        : "FAILED " + playId + " " + in.readUTF());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        long now = System.nanoTime();
        AudioModule.CLOCK.onPong(now, now, now); // server time = ours
    }

    @AfterEach
    void tearDown() throws Exception {
        Playback.stopAll();
        until(() -> Playback.active() == 0, SECOND);
        // workers and decodes are done, and every decoded track was let go
        assertTrue(until(() -> Pcm.held() == 0, 2 * SECOND), Pcm.held() + " bytes still held");
        VoiceOutput.set(null);
        AudioModule.CLOCK.reset();
        Playback.send = AudioModule::sendOn;
        Playback.afterClaim = () -> { };
        Playback.beforeDecode = () -> { };
        Config.karaokeLatencyMs = 160;
        client.shutdownNow();
        AudioModule.cache.close();
    }

    private static boolean until(BooleanSupplier done, long nanos) throws InterruptedException {
        long end = System.nanoTime() + nanos;
        while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
        return done.getAsBoolean();
    }

    /** A cached file the cache has checked: half a second of tone, or {@code junk} bytes. */
    private String cached(byte[] junk) throws Exception {
        byte[] bytes = junk;
        String ext = "ogg";
        if (bytes == null) {
            byte[] pcm = new byte[24_000 * 2];
            for (int i = 0; i < 24_000; i++) {
                short v = (short) (Math.sin(i * 0.05) * 8000);
                pcm[2 * i] = (byte) v;
                pcm[2 * i + 1] = (byte) (v >> 8);
            }
            Path tmp = dir.resolve("tone.tmpwav");
            AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(pcm), new AudioFormat(48_000f, 16, 1, true, false), 24_000),
                    AudioFileFormat.Type.WAVE, tmp.toFile());
            bytes = Files.readAllBytes(tmp);
            Files.delete(tmp);
            ext = "wav";
        }
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        Files.write(dir.resolve(hash + "." + ext), bytes);
        AudioModule.cache.offer(hash, bytes.length, ext, "connection");
        AudioModule.cache.awaitIdle();
        assertNotNull(AudioModule.cache.file(hash));
        return hash;
    }

    @Test
    void aKaraokePlayWaitingForItsFileForwardsNoMicAndStopEndsItAtOnce() throws Exception {
        Playback.start(7L, "ab".repeat(32), System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        Thread.sleep(100);
        assertEquals(1, Playback.active());
        assertNull(Playback.karaoke(), "the track isn't playing, so the mic isn't forwarded");
        Playback.stop(7L);
        assertTrue(until(() -> Playback.active() == 0, SECOND));
        assertTrue(sent.isEmpty(), "stopped by the server: nothing to tell it");
    }

    @Test
    void stopWakesAPlayParkedForADistantStart() throws Exception {
        String hash = cached(null);
        Playback.start(8L, hash, System.nanoTime() + 20 * SECOND, 0L, 1f, true, "connection", System.nanoTime());
        Thread.sleep(500); // decoded, now parked until 20 s from now
        assertEquals(1, Playback.active());
        long stopped = System.nanoTime();
        Playback.stop(8L);
        assertTrue(until(() -> Playback.active() == 0, SECOND));
        assertTrue(System.nanoTime() - stopped < 200_000_000L, "woken, not left to sleep out its 20 s");
    }

    @Test
    void aKaraokeTrackSaysStartedOnceAudibleAndForwardsTheMicOnlyThen() throws Exception {
        String hash = cached(null);
        Playback.start(9L, hash, System.nanoTime() + SECOND / 5, 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> sent.contains("STARTED 9"), 2 * SECOND));
        assertNotNull(Playback.karaoke(), "STARTED goes once a frame has: audible");
        assertEquals(List.of("STARTED 9"), sent);
        assertTrue(until(() -> Playback.active() == 0, 2 * SECOND), "half a second of track");
        assertNull(Playback.karaoke(), "after the track: not forwarded");
        assertEquals(List.of("STARTED 9"), sent, "its natural end says nothing more");
    }

    @Test
    void karaokeThatStopsPlayingMidTrackSaysFailedAfterStarted() throws Exception {
        // the singer would otherwise stay muted for the rest of the track
        java.util.concurrent.atomic.AtomicBoolean off = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger();
        VoiceOutput.set(new VoiceOutput() {
            @Override
            public java.util.function.Consumer<short[]> channel(int slot) {
                return frame -> {
                    if (frames.incrementAndGet() == 5) off.set(true); // turned off a few frames in
                };
            }

            @Override
            public String notReady() {
                return off.get() ? "voice chat is turned off" : null;
            }
        });
        String hash = cached(null);
        Playback.start(9L, hash, System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> sent.size() >= 2, 2 * SECOND), sent.toString());
        assertEquals(List.of("STARTED 9", "FAILED 9 voice chat is turned off"), sent);

        sent.clear();
        frames.set(0);
        VoiceOutput.set(slot -> frame -> {
            if (frames.incrementAndGet() == 5) throw new IllegalStateException("voice chat broke");
        });
        Playback.start(10L, hash, System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> sent.size() >= 2 && Playback.active() == 0, 2 * SECOND), sent.toString());
        assertEquals(List.of("STARTED 10", "FAILED 10 playback failed: IllegalStateException"), sent);
    }

    @Test
    void aTrackThatEndsBeforeItsStartedWentOutSaysFailedInstead() throws Exception {
        String hash = cached(null);
        List<BooleanSupplier> pending = new CopyOnWriteArrayList<>();
        List<String> types = new CopyOnWriteArrayList<>();
        Playback.send = (connection, bytes, still) -> { // held, like the client thread's queue
            pending.add(still);
            types.add(bytes[0] == AudioModule.STARTED ? "STARTED" : "FAILED");
        };
        Playback.start(9L, hash, System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> Playback.active() == 0, 2 * SECOND), "half a second of track, played out");
        assertEquals(List.of("STARTED", "FAILED"), types);
        // the client thread gets to them only now: STARTED finds the play over, so FAILED goes
        assertFalse(pending.get(0).getAsBoolean(), "STARTED after the end: not sent");
        assertTrue(pending.get(1).getAsBoolean(), "FAILED: the server never heard STARTED");

        // STARTED that did go first: the FAILED queued at the end stays back
        pending.clear();
        types.clear();
        Playback.send = (connection, bytes, still) -> {
            if (bytes[0] == AudioModule.STARTED) {
                assertTrue(still.getAsBoolean(), "STARTED goes at once");
            } else {
                pending.add(still);
            }
        };
        Playback.start(10L, hash, System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> Playback.active() == 0, 2 * SECOND));
        assertEquals(1, pending.size());
        assertFalse(pending.get(0).getAsBoolean(), "STARTED went: nothing more");

        // stopped by the server: nothing at all
        pending.clear();
        Playback.send = (connection, bytes, still) -> pending.add(still);
        Playback.start(11L, hash, System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> !pending.isEmpty(), 2 * SECOND));
        Playback.stop(11L);
        assertTrue(until(() -> Playback.active() == 0, 2 * SECOND));
        for (BooleanSupplier still : pending) assertFalse(still.getAsBoolean(), "stopped: nothing goes");
    }

    @Test
    void karaokePlaysThatCantPlayAreTurnedDownWithFailed() throws Exception {
        String hash = cached(null);
        String junk = cached(new byte[] {1, 2, 3});
        long now = System.nanoTime();
        Playback.start(1L, hash, now, 0L, 0f, true, "connection", System.nanoTime());
        Playback.start(2L, hash, now, -48_000L, 1f, true, "connection", System.nanoTime());
        Playback.start(3L, hash, now + 60 * SECOND, 0L, 1f, true, "connection", System.nanoTime());
        Playback.start(4L, junk, now, 0L, 1f, true, "connection", System.nanoTime());
        Playback.start(5L, hash, now, 0L, Float.NaN, false, "connection", System.nanoTime()); // not karaoke: only logged
        assertTrue(until(() -> sent.size() >= 4, 3 * SECOND));
        assertTrue(sent.contains("FAILED 1 it came with volume 0.0"));
        assertTrue(sent.contains("FAILED 2 it came with a negative start"));
        assertTrue(sent.contains("FAILED 3 it starts too far ahead"));
        assertTrue(sent.stream().anyMatch(s -> s.startsWith("FAILED 4 couldn't decode the track")), sent.toString());
        assertEquals(4, sent.size());
        assertTrue(until(() -> Playback.active() == 0, SECOND));
        assertEquals(0, Pcm.held(), "nothing decoded is left held");
    }

    @Test
    void manyPlaysAtOnceDontEachGetAThread() {
        int before = Thread.activeCount();
        for (long id = 0; id < 50; id++) Playback.start(id, "ab".repeat(32), System.nanoTime(), 0L, 1f, false, "connection", System.nanoTime());
        assertTrue(Playback.active() <= 20, "4 playing and 16 waiting at most, the rest turned down");
        assertTrue(Thread.activeCount() - before <= 5, "a few shared threads");
    }

    @Test
    void aPlayNoThreadPicksUpStillExpiresOnTime() throws Exception {
        String hash = cached(null);
        long now = System.nanoTime();
        for (long id = 100; id < 104; id++) Playback.start(id, hash, now + 20 * SECOND, 0L, 1f, false, "connection", now); // all players busy
        Playback.start(9L, hash, now, 0L, 1f, true, "connection", now - Playback.PREPARE_NANOS + SECOND / 5);
        assertTrue(until(() -> sent.contains("FAILED 9 too many tracks playing at once"), SECOND), sent.toString());
        assertEquals(4, Playback.active(), "it was taken out of the queue");
    }

    @Test
    void runningOutOfTimeSaysFailedEvenThoughItStopsItself() throws Exception {
        List<BooleanSupplier> pending = new CopyOnWriteArrayList<>();
        Playback.send = (connection, bytes, still) -> pending.add(still); // held, like the client thread's queue
        long now = System.nanoTime();
        // the file never comes: out of time in a fifth of a second
        Playback.start(9L, "ab".repeat(32), now, 0L, 1f, true, "connection", now - Playback.PREPARE_NANOS + SECOND / 5);
        assertTrue(until(() -> !pending.isEmpty() && Playback.active() == 0, 2 * SECOND));
        assertTrue(pending.get(0).getAsBoolean(), "its own stop doesn't hold back the FAILED");

        // stopped by the server while it waited: nothing goes, then or at its deadline
        pending.clear();
        now = System.nanoTime();
        Playback.start(10L, "cd".repeat(32), now, 0L, 1f, true, "connection", now - Playback.PREPARE_NANOS + SECOND / 5);
        Playback.stop(10L);
        Thread.sleep(400);
        assertTrue(pending.stream().noneMatch(BooleanSupplier::getAsBoolean), "STOP: no FAILED");
    }

    @Test
    void aFailedStillQueuedWhenTheServerEndsThePlayStaysBack() throws Exception {
        List<Runnable> queued = new CopyOnWriteArrayList<>();
        Playback.send = (connection, bytes, still) -> queued.add(() -> { // held: the client thread is busy
            if (still.getAsBoolean()) sent.add((bytes[0] == AudioModule.STARTED ? "STARTED " : "FAILED ") + java.nio.ByteBuffer.wrap(bytes, 1, 8).getLong());
        });
        long now = System.nanoTime();
        // out of time: FAILED queued, and the play leaves ACTIVE
        Playback.start(9L, "ab".repeat(32), now, 0L, 1f, true, "connection", now - Playback.PREPARE_NANOS + SECOND / 5);
        assertTrue(until(() -> queued.size() == 1 && Playback.active() == 0, 2 * SECOND));
        Playback.stop(9L); // the server's STOP, after the play was gone
        queued.forEach(Runnable::run);
        assertEquals(List.of(), sent, "STOP came first: no FAILED");

        // the same with a new PLAY of the same id: the old FAILED stays back, the new play's goes
        queued.clear();
        now = System.nanoTime();
        Playback.start(10L, "cd".repeat(32), now, 0L, 1f, true, "connection", now - Playback.PREPARE_NANOS + SECOND / 5);
        assertTrue(until(() -> queued.size() == 1 && Playback.active() == 0, 2 * SECOND));
        now = System.nanoTime();
        Playback.start(10L, "cd".repeat(32), now, 0L, 1f, true, "connection", now - Playback.PREPARE_NANOS + SECOND / 5);
        assertTrue(until(() -> queued.size() == 2 && Playback.active() == 0, 2 * SECOND));
        queued.forEach(Runnable::run);
        assertEquals(List.of("FAILED 10"), sent, "only the new play's");
    }

    @Test
    void aStopAfterManyOthersStillHoldsBackTheQueuedFailed() throws Exception {
        List<Runnable> queued = new CopyOnWriteArrayList<>();
        Playback.send = (connection, bytes, still) -> queued.add(() -> {
            if (still.getAsBoolean()) sent.add("FAILED " + java.nio.ByteBuffer.wrap(bytes, 1, 8).getLong());
        });
        long now = System.nanoTime();
        Playback.start(9L, "ab".repeat(32), now, 0L, 1f, true, "connection", now - Playback.PREPARE_NANOS + SECOND / 5);
        assertTrue(until(() -> queued.size() == 1 && Playback.active() == 0, 2 * SECOND));
        for (long other = 100; other < 140; other++) Playback.stop(other); // more than any history would keep
        Playback.stop(9L);
        queued.forEach(Runnable::run);
        assertEquals(List.of(), sent);
        assertEquals(0, Playback.reporting(), "nothing held once its report ran");
    }

    @Test
    void aReplacementPlayThatIsTurnedDownStillEndsTheOldOne() throws Exception {
        String hash = cached(null);
        long now = System.nanoTime();
        Playback.start(9L, hash, now, 0L, 1f, false, "connection", now);
        assertTrue(until(() -> Playback.active() == 1, SECOND));
        Playback.start(9L, hash, now, 0L, 0f, true, "connection", now); // volume 0: turned down
        assertTrue(until(() -> Playback.active() == 0 && !sent.isEmpty(), 2 * SECOND), sent.toString());
        assertEquals(List.of("FAILED 9 it came with volume 0.0"), sent, "the new one says why, the old one stopped");
    }

    @Test
    void aStopWhileAFailureIsClaimedWaitsAndThenHoldsItsFailedBack() throws Exception {
        java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch claimed = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Playback.afterClaim = () -> {
            claimed.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        long now = System.nanoTime();
        // a karaoke track that isn't here: the timer claims its failure, and stalls there
        Playback.start(9L, "ab".repeat(32), now, 0L, 1f, true, "connection", now - Playback.PREPARE_NANOS + SECOND / 5);
        Thread stopper = new Thread(() -> Playback.stop(9L));
        // in the game a STOP runs on the client thread, so no report goes out before it is done
        client.execute(() -> {
            try {
                stopped.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertTrue(claimed.await(2, java.util.concurrent.TimeUnit.SECONDS));
            stopper.start();
            Thread.sleep(150);
            assertTrue(stopper.isAlive(), "the STOP waits until the claim's report is registered");
        } finally {
            Playback.afterClaim = () -> { };
            release.countDown();
        }
        stopper.join(2_000);
        assertFalse(stopper.isAlive());
        stopped.countDown();
        assertTrue(until(() -> Playback.active() == 0 && Playback.reporting() == 0, 2 * SECOND));
        Thread.sleep(100);
        assertEquals(List.of(), sent, "the STOP found it: no FAILED");
    }

    @Test
    void stoppedPlaysLeaveNoTimersBehind() throws Exception {
        for (long id = 1; id <= 1000; id++) {
            long now = System.nanoTime();
            Playback.start(id, "ab".repeat(32), now, 0L, 1f, false, "connection", now);
            Playback.stop(id);
        }
        assertTrue(Playback.timersQueued() < 10, Playback.timersQueued() + " timers queued after 1000 PLAY/STOP");
    }

    @Test
    void cancelledDecodesLeaveTheQueueBehindAStalledDecoder() throws Exception {
        java.util.concurrent.CountDownLatch running = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Playback.beforeDecode = () -> {
            running.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            String hash = cached(null);
            int most = 0;
            for (long id = 1; id <= 50; id++) {
                long now = System.nanoTime();
                Playback.start(id, hash, now, 0L, 1f, false, "connection", now);
                if (id == 1) assertTrue(running.await(2, java.util.concurrent.TimeUnit.SECONDS), "the first decode runs and stalls");
                else assertTrue(until(() -> Playback.decodesQueued() >= 1, 2 * SECOND), "play " + id + "'s decode waits");
                most = Math.max(most, Playback.decodesQueued());
                Playback.stop(id);
                assertTrue(until(() -> Playback.decodesWanted() == 0, 2 * SECOND), "play " + id + " let its decode go");
            }
            assertTrue(most <= 1, most + " decodes waiting at once");
            assertEquals(0, Playback.decodesQueued(), "every cancelled decode left the queue");
        } finally {
            Playback.beforeDecode = () -> { };
            release.countDown();
        }
    }

    /** Track samples of the VOCALs sent. */
    private List<Long> vocals() {
        return sent.stream().filter(s -> s.startsWith("VOCAL ")).map(s -> Long.parseLong(s.substring(s.lastIndexOf(' ') + 1))).toList();
    }

    @Test
    void theSingersLastNotesAreForwardedForTheOutputLatencyAfterTheTrackAndNoLonger() throws Exception {
        String hash = cached(null); // 24 000 samples
        long start = System.nanoTime() + SECOND / 5;
        Playback.start(9L, hash, start, 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> Playback.karaoke() != null, 2 * SECOND));
        long tailEnd = start + SECOND / 2 + Config.karaokeLatencyMs * 1_000_000L + 2 * Playback.FRAME_NANOS;
        long lastSeen = 0;
        while (System.nanoTime() - tailEnd < 150_000_000L) {
            long now = System.nanoTime();
            if (Playback.karaoke() != null) {
                lastSeen = now;
                Karaoke.onMicFrame(new short[Playback.FRAME]);
            }
            Thread.sleep(2);
        }
        assertTrue(until(() -> Playback.active() == 0, SECOND));
        long slack = 5_000_000L; // the start as placed by the clock
        assertTrue(lastSeen >= tailEnd - 30_000_000L, "forwarded until " + (lastSeen - tailEnd) / 1_000_000 + " ms from the tail's end");
        assertTrue(lastSeen <= tailEnd + slack, "not after: " + (lastSeen - tailEnd) / 1_000_000 + " ms");
        Thread.sleep(50); // the client thread
        long latest = vocals().stream().mapToLong(Long::longValue).max().orElse(0);
        assertTrue(latest >= 24_000 - Playback.FRAME, "notes sung to the last frame got through: " + latest);
        assertTrue(latest <= 24_000 + Playback.FRAME + 48 * 5, "none timed after the tail: " + latest);
    }

    @Test
    void stopOrVoiceChatGoingEndsTheTailAtOnce() throws Exception {
        String hash = cached(null);
        long start = System.nanoTime();
        Playback.start(9L, hash, start, 0L, 1f, true, "connection", start);
        // past the last frame's own window (it went about 60 ms before the end), inside the tail (200 ms past it)
        long inTail = start + SECOND / 2 + 120_000_000L;
        assertTrue(until(() -> System.nanoTime() - inTail >= 0, 2 * SECOND));
        assertNotNull(Playback.karaoke(), "in the tail");
        Playback.stop(9L);
        assertNull(Playback.karaoke(), "a STOP ends it");
        assertTrue(until(() -> Playback.active() == 0, SECOND));

        java.util.concurrent.atomic.AtomicBoolean off = new java.util.concurrent.atomic.AtomicBoolean();
        VoiceOutput.set(new VoiceOutput() {
            @Override
            public java.util.function.Consumer<short[]> channel(int slot) {
                return frame -> { };
            }

            @Override
            public String notReady() {
                return off.get() ? "voice chat is turned off" : null;
            }
        });
        sent.clear();
        Config.karaokeLatencyMs = 2_000; // put back after each test
        long again = System.nanoTime();
        Playback.start(10L, hash, again, 0L, 1f, true, "connection", again);
        long inTail2 = again + SECOND / 2 + 120_000_000L;
        assertTrue(until(() -> System.nanoTime() - inTail2 >= 0, 2 * SECOND));
        assertNotNull(Playback.karaoke(), "in the tail");
        off.set(true);
        assertTrue(until(() -> Playback.karaoke() == null, SECOND / 2), "voice chat going ends it long before its 2 s are over");
        assertTrue(until(() -> Playback.active() == 0, SECOND));
        assertEquals(List.of("STARTED 10"), sent, "the track had ended: nothing to say");
    }

    @Test
    void aDisconnectDropsTheKaraokeEncoder() throws Exception {
        String hash = cached(null);
        long now = System.nanoTime();
        Playback.start(9L, hash, now, 0L, 1f, true, "connection", now);
        assertTrue(until(() -> Playback.karaoke() != null, 2 * SECOND));
        Karaoke.onMicFrame(new short[Playback.FRAME]);
        assertTrue(Karaoke.hasEncoder());
        Playback.stopAll();
        Karaoke.reset();
        assertFalse(Karaoke.hasEncoder());
    }

    @Test
    void theStartIsPlacedWithTheClockAsItWasWhenPlayCame(@TempDir Path elsewhere) throws Exception {
        String tone = cached(null);
        FileCache full = AudioModule.cache;
        FileCache empty = new FileCache(elsewhere, new MusicFolders(List.of()), (c, t, h) -> { }); // not here yet
        AudioModule.cache = empty;
        long now = System.nanoTime();
        Playback.start(11L, tone, now + SECOND / 2, 0L, 1f, true, "connection", now); // the server's clock is ours
        Thread.sleep(100); // waiting for the file
        // a new sample says the server is 100 s behind: placed by it, the start would be far ahead and fail
        AudioModule.CLOCK.reset();
        long t = System.nanoTime();
        AudioModule.CLOCK.onPong(t, t - 100 * SECOND, t);
        AudioModule.cache = full; // the file arrives
        empty.close();
        assertTrue(until(() -> !sent.isEmpty(), 3 * SECOND), sent.toString());
        assertEquals("STARTED 11", sent.get(0), "placed by the clock at PLAY");
    }

    @Test
    void manyShortPlaysUseNoMoreThanFourVoiceChannels() throws Exception {
        java.util.Set<java.util.UUID> ids = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger();
        VoiceOutput.set(slot -> {
            ids.add(VoiceOutput.slotId(slot));
            return frame -> frames.incrementAndGet();
        });
        String hash = cached(null);
        for (long id = 1; id <= 50; id++) {
            long now = System.nanoTime();
            Playback.start(id, hash, now, 0L, 1f, false, "connection", now);
            if (id % 4 == 0) {
                assertTrue(until(() -> frames.get() > 0, 2 * SECOND));
                for (long stop = id - 3; stop <= id; stop++) Playback.stop(stop);
                assertTrue(until(() -> Playback.active() == 0, 2 * SECOND));
            }
        }
        Playback.stopAll();
        assertTrue(until(() -> Playback.active() == 0, 2 * SECOND));
        assertTrue(ids.size() >= 1 && ids.size() <= 4, ids.size() + " channels for 50 plays");
    }

    @Test
    void karaokeWithVoiceChatNotConnectedSaysSo() throws Exception {
        java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger();
        VoiceOutput.set(new VoiceOutput() {
            @Override
            public java.util.function.Consumer<short[]> channel(int slot) {
                return frame -> frames.incrementAndGet();
            }

            @Override
            public String notReady() {
                return "voice chat is not connected";
            }
        });
        String hash = cached(null);
        Playback.start(9L, hash, System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> !sent.isEmpty() && Playback.active() == 0, 2 * SECOND));
        assertEquals(List.of("FAILED 9 voice chat is not connected"), sent);
        assertEquals(0, frames.get(), "no frame counted as heard");
    }

    @Test
    void karaokeWithVoiceChatTurnedOffSaysFailedNotStarted() throws Exception {
        // found on a real 26.2 client: SVC disabled (not set up) took the frames, played silence, and STARTED went
        List<short[]> frames = new CopyOnWriteArrayList<>();
        VoiceOutput.set(new VoiceOutput() {
            @Override
            public java.util.function.Consumer<short[]> channel(int slot) {
                return frames::add;
            }

            @Override
            public String notReady() {
                return "voice chat is turned off";
            }
        });
        String hash = cached(null);
        Playback.start(9L, hash, System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        Playback.start(10L, hash, System.nanoTime(), 0L, 1f, false, "connection", System.nanoTime()); // not karaoke: plays
        assertTrue(until(() -> !sent.isEmpty() && Playback.active() == 0, 2 * SECOND));
        assertEquals(List.of("FAILED 9 voice chat is turned off"), sent);
        assertFalse(frames.isEmpty(), "the plain play still went to voice chat");
    }

    @Test
    void aKaraokePlayThatEndsBeforeItsFirstFrameSaysFailed() throws Exception {
        String hash = cached(null);
        Playback.start(9L, hash, System.nanoTime(), 48_000L * 5, 1f, true, "connection", System.nanoTime()); // past the end
        assertTrue(until(() -> !sent.isEmpty(), 2 * SECOND));
        assertEquals(List.of("FAILED 9 the track ended before it played"), sent);
    }

    @Test
    void theHorizonCountsFromWhenThePlayArrived() throws Exception {
        String hash = cached(null);
        long now = System.nanoTime();
        Playback.start(9L, hash, now + 15 * SECOND, 0L, 1f, true, "connection", now - 20 * SECOND);
        assertTrue(until(() -> !sent.isEmpty(), 2 * SECOND));
        assertEquals(List.of("FAILED 9 it starts too far ahead"), sent);
    }

    @Test
    void aStartedQueuedForAPlayStoppedMeanwhileDoesntGo() throws Exception {
        String hash = cached(null);
        List<BooleanSupplier> pending = new CopyOnWriteArrayList<>();
        Playback.send = (connection, bytes, still) -> pending.add(still); // held, like the client thread's queue
        Playback.start(9L, hash, System.nanoTime(), 0L, 1f, true, "connection", System.nanoTime());
        assertTrue(until(() -> !pending.isEmpty(), 2 * SECOND));
        assertTrue(pending.get(0).getAsBoolean(), "still current");
        Playback.stop(9L);
        assertFalse(pending.get(0).getAsBoolean(), "stopped before it went: not sent");
    }

    @Test
    void aClockChangeMidTrackDoesntMoveIt() throws Exception {
        String hash = cached(null);
        java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger();
        VoiceOutput.set(slot -> frame -> frames.incrementAndGet());
        long start = System.nanoTime();
        Playback.start(9L, hash, start + SECOND / 5, 0L, 1f, false, "connection", start);
        assertTrue(until(() -> frames.get() > 0, 2 * SECOND));
        long now = System.nanoTime();
        AudioModule.CLOCK.onPong(now, now + 10 * SECOND, now); // the server's clock jumps 10 s
        assertTrue(until(() -> Playback.active() == 0, 2 * SECOND));
        assertEquals(25, frames.get(), "every frame of the half second, none skipped");
        long took = System.nanoTime() - start;
        assertTrue(took > 600_000_000L && took < 1_200_000_000L, took / 1_000_000 + " ms");
    }
}
