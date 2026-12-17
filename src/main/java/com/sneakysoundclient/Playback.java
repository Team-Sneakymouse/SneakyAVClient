package com.sneakysoundclient;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * One PLAY: waits for the file, decodes it and feeds 960-sample frames to SVC, paced by the synced server clock. Plays
 * run on a few shared threads; a file is decoded once however many plays want it at the same time; a play gives up if
 * its file and clock aren't ready within {@link #PREPARE_NANOS}.
 */
public final class Playback implements Runnable {

    public static final int FRAME = 960;
    private static final long LATE_NANOS = 60_000_000L; // further behind than this: skip ahead
    private static final long LEAD_NANOS = 40_000_000L; // frames are handed to voice chat this early
    static final long PREPARE_NANOS = 60_000_000_000L;
    private static final int PLAYERS = 4;
    private static final Map<Long, Playback> ACTIVE = new ConcurrentHashMap<>();
    private static final Map<Path, CompletableFuture<short[]>> DECODING = new ConcurrentHashMap<>();
    private static final ExecutorService DECODER = Executors.newSingleThreadExecutor(r -> daemon(r, "SneakySoundClient decode"));
    private static final ExecutorService PLAYING = new ThreadPoolExecutor(PLAYERS, PLAYERS, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16), r -> {
                Thread t = daemon(r, "SneakySoundClient play");
                t.setPriority(Thread.MAX_PRIORITY);
                return t;
            });

    final long playId;
    final String hash;
    final long startServerNanos;
    final long fromSample;
    final float volume;
    final boolean karaoke;
    /** The connection the PLAY came on: VOCAL for it goes there only. */
    final Object connection;
    private volatile boolean stopped;
    /** Set while frames go out, so the mic is forwarded only while the singer actually hears the track. */
    private volatile boolean playing;
    private volatile Thread thread;

    private Playback(long playId, String hash, long startServerNanos, long fromSample, float volume, boolean karaoke,
                     Object connection) {
        this.playId = playId;
        this.hash = hash.toLowerCase();
        this.startServerNanos = startServerNanos;
        this.fromSample = fromSample;
        this.volume = volume;
        this.karaoke = karaoke;
        this.connection = connection;
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public static void start(long playId, String hash, long startServerNanos, long fromSample, float volume,
                             boolean karaoke, Object connection) {
        if (VoiceOutput.get() == null) return; // no Simple Voice Chat: nothing to play through
        Playback playback = new Playback(playId, hash, startServerNanos, fromSample, volume, karaoke, connection);
        Playback old = ACTIVE.put(playId, playback);
        if (old != null) old.stop();
        try {
            PLAYING.execute(playback);
        } catch (RejectedExecutionException e) {
            ACTIVE.remove(playId, playback);
            SneakySoundClient.LOGGER.warn("Too many plays at once: play {} skipped", playId);
        }
    }

    public static void stop(long playId) {
        Playback playback = ACTIVE.remove(playId);
        if (playback != null) playback.stop();
    }

    public static void stopAll() {
        ACTIVE.values().forEach(Playback::stop);
        ACTIVE.clear();
    }

    private void stop() {
        stopped = true;
        playing = false;
        Thread t = thread;
        if (t != null) LockSupport.unpark(t);
    }

    /** The karaoke play whose track is playing right now, if any. */
    static Playback karaoke() {
        for (Playback p : ACTIVE.values()) if (p.karaoke && p.playing && !p.stopped) return p;
        return null;
    }

    /** Plays waiting or playing. For tests. */
    static int active() {
        return ACTIVE.size();
    }

    /** Track position (48 kHz samples) at the given server time. */
    long positionAt(long serverNanos) {
        return fromSample + Math.floorDiv((serverNanos - startServerNanos) * 48L, 1_000_000L); // 48 samples per ms
    }

    private long serverTimeOf(long sample) {
        return startServerNanos + (sample - fromSample) * 1_000_000_000L / AudioDecoder.RATE;
    }

    @Override
    public void run() {
        thread = Thread.currentThread();
        try {
            // Wait for the file (PLAY may arrive before the last CHUNK) and for a clock sample, not for ever.
            long deadline = System.nanoTime() + PREPARE_NANOS;
            Path file;
            while ((file = SneakySoundClient.cache.file(hash)) == null || !SneakySoundClient.CLOCK.isSynced()) {
                if (stopped) return;
                if (System.nanoTime() > deadline) {
                    SneakySoundClient.LOGGER.warn("Play {} gave up: file {}, clock {}", playId,
                            file == null ? "not here" : "ready", SneakySoundClient.CLOCK.isSynced() ? "synced" : "not synced");
                    return;
                }
                LockSupport.parkNanos(50_000_000L);
            }
            short[] pcm = decoded(file, deadline);
            if (pcm == null) return;
            SneakySoundClient.LOGGER.info("Playing {} from sample {}{}", file.getFileName(), fromSample, karaoke ? " (karaoke)" : "");
            Consumer<short[]> channel = VoiceOutput.get().openChannel();
            Clock clock = SneakySoundClient.CLOCK;

            long next = Math.max(fromSample, positionAt(clock.serverNow()));
            short[] frame = new short[FRAME];
            while (!stopped && next < pcm.length) {
                long due = serverTimeOf(next);
                long now = clock.serverNow();
                if (now - due > LATE_NANOS) {
                    next = positionAt(now); // late: skip ahead, never drift
                    continue;
                }
                // Hand frames over a little early: if voice chat's queue ever runs dry it inserts 100 ms of silence
                // and this play stays that much later for good. The lead is a constant delay, covered by
                // karaoke-latency-ms. STOP wakes it.
                if (due - LEAD_NANOS > now) {
                    LockSupport.parkNanos(due - LEAD_NANOS - now);
                    continue;
                }
                for (int i = 0; i < FRAME; i++) {
                    long s = next + i;
                    float v = s >= 0 && s < pcm.length ? pcm[(int) s] * volume : 0;
                    frame[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
                }
                channel.accept(frame.clone());
                playing = !stopped;
                next += FRAME;
            }
        } catch (Exception e) {
            SneakySoundClient.LOGGER.warn("Playback {} failed: {}", playId, e.toString());
        } finally {
            playing = false;
            thread = null;
            ACTIVE.remove(playId, this);
        }
    }

    /** The file decoded, shared with other plays decoding it now; null if stopped or past [deadline]. */
    private short[] decoded(Path file, long deadline) throws Exception {
        CompletableFuture<short[]> decoding = DECODING.computeIfAbsent(file, f -> CompletableFuture.supplyAsync(() -> {
            try {
                return AudioDecoder.decode(f);
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, DECODER));
        decoding.whenComplete((pcm, e) -> DECODING.remove(file, decoding)); // the next play reads the file again

        while (!stopped && System.nanoTime() < deadline) {
            try {
                return decoding.get(50, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                // check for STOP, then wait on
            } catch (ExecutionException e) {
                throw e.getCause() instanceof Exception cause ? cause : e;
            }
        }
        return null;
    }
}
