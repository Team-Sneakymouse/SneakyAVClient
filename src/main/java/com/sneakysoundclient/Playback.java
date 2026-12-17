package com.sneakysoundclient;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * One PLAY: waits for the file, decodes it and feeds 960-sample frames to SVC, paced by the synced server clock. Plays
 * run on a few shared threads. A PLAY with a volume that isn't above 0, a negative start or a start further ahead than
 * {@link #HORIZON_NANOS} is turned down, and one whose file, clock and decoding aren't ready {@link #PREPARE_NANOS}
 * after it arrived gives up.
 *
 * <p>Files are decoded on one thread, once however many plays want them at the same time; a decode nobody waits for
 * any more (STOP, a timeout, a disconnect) is cancelled, queued or running, and its audio let go.
 *
 * <p>A karaoke play tells the server STARTED when its first frame of the track goes out (from then on the singer's mic
 * is forwarded, while the track is audible), or FAILED with a reason if it can't play.
 */
public final class Playback implements Runnable {

    public static final int FRAME = 960;
    private static final long LATE_NANOS = 60_000_000L; // further behind than this: skip ahead
    private static final long LEAD_NANOS = 40_000_000L; // frames are handed to voice chat this early
    static final long PREPARE_NANOS = 30_000_000_000L;
    static final long HORIZON_NANOS = 30_000_000_000L;
    static final float MAX_VOLUME = 8f;
    private static final int PLAYERS = 4;
    private static final Map<Long, Playback> ACTIVE = new ConcurrentHashMap<>();
    /** Sends STARTED and FAILED; tests catch them here. */
    static volatile BiConsumer<Object, byte[]> send = SneakySoundClient::sendOn;
    /** Decodes by file, while some play wants them. Guarded by itself. */
    private static final Map<Path, Decode> DECODES = new HashMap<>();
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
    /** The connection the PLAY came on: VOCAL, STARTED and FAILED for it go there only. */
    final Object connection;
    /** When the PLAY arrived: the time to get ready counts from here. */
    private final long received;
    private volatile boolean stopped;
    /** Set while frames of the track go out, so the mic is forwarded only while the singer hears it. */
    private volatile boolean playing;
    private volatile Thread thread;

    private Playback(long playId, String hash, long startServerNanos, long fromSample, float volume, boolean karaoke,
                     Object connection, long received) {
        this.playId = playId;
        this.hash = hash.toLowerCase();
        this.startServerNanos = startServerNanos;
        this.fromSample = fromSample;
        this.volume = volume;
        this.karaoke = karaoke;
        this.connection = connection;
        this.received = received;
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public static void start(long playId, String hash, long startServerNanos, long fromSample, float volume,
                             boolean karaoke, Object connection) {
        Playback playback = new Playback(playId, hash, startServerNanos, fromSample, volume, karaoke, connection, System.nanoTime());
        String wrong = !(volume > 0 && volume <= MAX_VOLUME) ? "it came with volume " + volume
                : fromSample < 0 ? "it came with a negative start"
                : !playback.hash.matches("[0-9a-f]{64}") ? "it came with no proper hash"
                : VoiceOutput.get() == null ? "Simple Voice Chat isn't running"
                : null;
        if (wrong != null) {
            playback.fail(wrong);
            return;
        }
        Playback old = ACTIVE.put(playId, playback);
        if (old != null) old.stop();
        try {
            PLAYING.execute(playback);
        } catch (RejectedExecutionException e) {
            ACTIVE.remove(playId, playback);
            playback.fail("too many tracks playing at once");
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

    /** The karaoke play whose track is audible right now, if any. */
    static Playback karaoke() {
        for (Playback p : ACTIVE.values()) if (p.karaoke && p.playing && !p.stopped) return p;
        return null;
    }

    /** Plays waiting or playing. For tests. */
    static int active() {
        return ACTIVE.size();
    }

    /** Couldn't play: logged, and for karaoke the server is told, so it ends the karaoke and unmutes the singer. */
    private void fail(String reason) {
        if (stopped) return; // the server stopped it: nothing to tell
        SneakySoundClient.LOGGER.warn("Play {} couldn't play: {}", playId, reason);
        if (karaoke) send.accept(connection, SneakySoundClient.bytes(SneakySoundClient.FAILED, out -> {
            out.writeLong(playId);
            out.writeUTF(reason);
        }));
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
        Decode decode = null;
        try {
            long deadline = received + PREPARE_NANOS;
            Clock clock = SneakySoundClient.CLOCK;
            // Wait for the file (PLAY may arrive before the last CHUNK) and for a clock sample, not for ever.
            Path file;
            while ((file = SneakySoundClient.cache.file(hash)) == null || !clock.isSynced()) {
                if (stopped) return;
                if (System.nanoTime() > deadline) {
                    fail(file == null ? "the track isn't here" : "no clock from the server");
                    return;
                }
                LockSupport.parkNanos(50_000_000L);
            }
            if (startServerNanos - clock.serverNow() > HORIZON_NANOS) {
                fail("it starts too far ahead");
                return;
            }
            decode = Decode.join(file);
            Pcm pcm = decode.await(this, deadline);
            if (pcm == null) return;
            SneakySoundClient.LOGGER.info("Playing {} from sample {}{}", file.getFileName(), fromSample, karaoke ? " (karaoke)" : "");
            VoiceOutput output = VoiceOutput.get();
            Consumer<short[]> channel = output == null ? null : output.openChannel();
            if (channel == null) {
                fail("Simple Voice Chat isn't running");
                return;
            }
            SneakySoundClient.cache.pin(hash, (long) pcm.length * 1_000_000_000L / AudioDecoder.RATE + 60_000_000_000L);

            long next = Math.max(fromSample, positionAt(clock.serverNow()));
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
                short[] frame = new short[FRAME];
                for (int i = 0; i < FRAME; i++) {
                    long s = next + i;
                    float v = s < pcm.length ? pcm.get((int) s) * volume : 0;
                    frame[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
                }
                channel.accept(frame);
                if (!playing && !stopped) {
                    playing = true;
                    if (karaoke) send.accept(connection, SneakySoundClient.bytes(SneakySoundClient.STARTED, out -> out.writeLong(playId)));
                }
                next += FRAME;
            }
        } catch (Exception e) {
            fail("playback failed: " + e.getClass().getSimpleName());
        } finally {
            playing = false;
            thread = null;
            if (decode != null) decode.leave();
            ACTIVE.remove(playId, this);
        }
    }

    /** One file decoding, or decoded, for the plays that want it; cancelled and let go once none do. */
    private static final class Decode {
        final Path file;
        /** Plays using it; guarded by {@link #DECODES}. */
        int users;
        volatile boolean cancelled;
        final CompletableFuture<Pcm> result = new CompletableFuture<>();
        Future<?> task;

        private Decode(Path file) {
            this.file = file;
        }

        static Decode join(Path file) {
            synchronized (DECODES) {
                Decode decode = DECODES.get(file);
                if (decode == null || decode.result.isCompletedExceptionally()) {
                    Decode fresh = new Decode(file);
                    fresh.task = DECODER.submit(fresh::run);
                    DECODES.put(file, fresh);
                    decode = fresh;
                }
                decode.users++;
                return decode;
            }
        }

        void leave() {
            synchronized (DECODES) {
                if (--users > 0) return;
                DECODES.remove(file, this);
                cancelled = true;
                task.cancel(false); // still queued: never runs
                if (result.isDone() && !result.isCompletedExceptionally()) result.join().free();
                else result.cancel(false);
            }
        }

        private void run() {
            try {
                Pcm pcm = AudioDecoder.decode(file, AudioDecoder.MAX_SECONDS, () -> cancelled);
                synchronized (DECODES) {
                    if (users == 0) pcm.free();
                    else result.complete(pcm);
                }
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        }

        /** The audio; null if {@code play} stopped or failed (it's told why) first. */
        Pcm await(Playback play, long deadline) {
            while (!play.stopped) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    play.fail("the track took too long to load");
                    return null;
                }
                try {
                    return result.get(Math.min(left, 50_000_000L), TimeUnit.NANOSECONDS);
                } catch (TimeoutException ignored) {
                    // check for STOP, then wait on
                } catch (CancellationException e) {
                    return null;
                } catch (ExecutionException e) {
                    // the details stay here: an exception's message can hold a local path
                    SneakySoundClient.LOGGER.warn("Play {}: decoding {} failed: {}", play.playId, file.getFileName(), e.getCause().toString());
                    play.fail("couldn't decode the track");
                    return null;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return null;
        }
    }
}
