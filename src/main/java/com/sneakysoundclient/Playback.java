package com.sneakysoundclient;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * One PLAY: waits for the file, decodes it and feeds 960-sample frames to SVC. Plays run on a few shared threads. A PLAY
 * with a volume that isn't above 0, a bad start or a start further ahead than {@link #HORIZON_NANOS} from its arrival
 * is turned down, and one whose file, clock and decoding aren't ready {@link #PREPARE_NANOS} after it arrived gives up,
 * whether or not a thread has picked it up yet.
 *
 * <p>Timing is on this client's own monotonic clock: the server clock is read once, to turn the PLAY's start into a
 * local time, and clock changes after that don't move the track. Every wait is bounded.
 *
 * <p>Files are decoded on one thread, once however many plays want them at the same time; a decode nobody waits for
 * any more (STOP, a timeout, a disconnect) is cancelled, queued or running, and its audio let go. The file is held in
 * the cache from the moment it's found until the play ends.
 *
 * <p>A karaoke play tells the server STARTED when its first frame of the track goes out (from then on the singer's mic
 * is forwarded, while frames of the track keep going out), or FAILED with a reason if it can't play, once, whichever
 * comes first; a play that ends before its first frame without a STOP says FAILED. What it sends is checked again when
 * it actually goes: nothing goes for a play stopped meanwhile.
 */
public final class Playback implements Runnable {

    public static final int FRAME = 960;
    private static final long LATE_NANOS = 60_000_000L; // further behind than this: skip ahead
    private static final long LEAD_NANOS = 40_000_000L; // frames are handed to voice chat this early
    static final long PREPARE_NANOS = 30_000_000_000L;
    static final long HORIZON_NANOS = 30_000_000_000L;
    /** The mic counts for karaoke only while a frame of the track went out this recently. */
    static final long AUDIBLE_NANOS = 100_000_000L;
    static final long FRAME_NANOS = 20_000_000L;
    /** A start further back than the longest track (and a minute) is turned down, so positions can't overflow. */
    private static final long MAX_PAST_NANOS = (AudioDecoder.MAX_SECONDS + 60L) * 1_000_000_000L;
    static final float MAX_VOLUME = 8f;
    private static final int PLAYERS = 4;
    /** Which of the {@link #PLAYERS} voice channel slots a play holds; guarded by itself. */
    private static final boolean[] SLOTS = new boolean[PLAYERS];

    /** A free slot: there's always one, as only {@link #PLAYERS} plays run at once. */
    private static int claimSlot() {
        synchronized (SLOTS) {
            for (int i = 0; i < SLOTS.length; i++) {
                if (!SLOTS[i]) {
                    SLOTS[i] = true;
                    return i;
                }
            }
        }
        throw new IllegalStateException("no free voice channel slot");
    }

    private static void releaseSlot(int slot) {
        synchronized (SLOTS) {
            SLOTS[slot] = false;
        }
    }
    private static final Map<Long, Playback> ACTIVE = new ConcurrentHashMap<>();

    /** Sends a message for a play once {@code still} says it's still wanted, at the moment it goes. Tests catch them here. */
    interface Sender {
        void send(Object connection, byte[] message, BooleanSupplier still);
    }

    static volatile Sender send = SneakySoundClient::sendOn;
    /** Decodes by file, while some play wants them. Guarded by itself. */
    private static final Map<Path, Decode> DECODES = new HashMap<>();
    /** One decode at a time, and at most 8 waiting: a cancelled one leaves the queue at once, and past 8 a play fails. */
    private static final ThreadPoolExecutor DECODER = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8), r -> daemon(r, "SneakySoundClient decode"));
    private static final ThreadPoolExecutor PLAYING = new ThreadPoolExecutor(PLAYERS, PLAYERS, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16), r -> {
                Thread t = daemon(r, "SneakySoundClient play");
                t.setPriority(Thread.MAX_PRIORITY);
                return t;
            });
    /** Gives up on plays not ready in time, whether a play thread has them yet or not. */
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, r -> daemon(r, "SneakySoundClient play timer"));

    static {
        TIMER.setRemoveOnCancelPolicy(true); // a STOP takes its 30 s timer out now, not when it would have fired
    }

    private static final int PREPARING = 0, READY = 1, EXPIRED = 2;

    final long playId;
    final String hash;
    final long startServerNanos;
    final long fromSample;
    final float volume;
    final boolean karaoke;
    /** The connection the PLAY came on: VOCAL, STARTED and FAILED for it go there only. */
    final Object connection;
    /** When the PLAY arrived (System.nanoTime()): the time to get ready and the horizon count from here. */
    private final long received;
    private volatile boolean stopped;
    /** Stopped by the server (STOP, a new play with its id, or leaving): then its FAILED is no news to it. */
    private volatile boolean stoppedByServer;
    /** Stands for this play where something keeps state per play (the karaoke encoder) without holding the play. */
    final Object token = new Object();
    /** The clock's offset when the PLAY came, if it had one: where the start is on our clock, whatever comes after. */
    private final Long offsetAtPlay;

    /**
     * Plays with a report (STARTED, FAILED) queued for the client thread, by id, until it runs: in [ACTIVE] or not, a
     * STOP or PLAY for the id marks them ended by the server, and their FAILED stays back. Each entry counts its reports.
     */
    private static final java.util.Map<Long, java.util.Map<Playback, Integer>> REPORTING = new ConcurrentHashMap<>();

    /**
     * Held while a play claims its failure and registers its FAILED in [REPORTING], while it leaves [ACTIVE] at its end,
     * and while the server's STOP or PLAY ends plays: a play is always in one map or the other when that looks.
     */
    private static final Object ENDING = new Object();
    /** Out of [ACTIVE] by its own end or expiry: no failure is claimed after that. Guarded by [ENDING]. */
    private boolean gone;
    /** Runs once a failure is claimed, before its report is registered. For tests. */
    static volatile Runnable afterClaim = () -> { };

    /** The server ended every play with this id so far: running, waiting, or with a report still queued. */
    private static void endedByServer(long playId) {
        synchronized (ENDING) {
            Playback active = ACTIVE.remove(playId);
            if (active != null) active.stopByServer();
            mark(playId);
        }
    }

    /** Plays with a report queued under this id are ended by the server (per key, as the reports change them). */
    private static void mark(long playId) {
        REPORTING.computeIfPresent(playId, (id, plays) -> {
            plays.keySet().forEach(p -> p.stoppedByServer = true);
            return plays;
        });
    }

    /** Sends a report for this play, held while it's queued so the server ending the play reaches it. */
    private void report(byte[] message, BooleanSupplier still) {
        synchronized (ENDING) {
            register();
        }
        queue(message, still);
    }

    private void register() {
        REPORTING.compute(playId, (id, plays) -> {
            if (plays == null) plays = new java.util.HashMap<>();
            plays.merge(this, 1, Integer::sum);
            return plays;
        });
    }

    private void queue(byte[] message, BooleanSupplier still) {
        send.send(connection, message, () -> {
            REPORTING.computeIfPresent(playId, (id, plays) -> {
                plays.computeIfPresent(this, (p, n) -> n == 1 ? null : n - 1);
                return plays.isEmpty() ? null : plays;
            });
            return still.getAsBoolean();
        });
    }

    /** Pending reports, for tests. */
    static int reporting() {
        return REPORTING.size();
    }

    /** Timers and decodes waiting, for tests. */
    static int timersQueued() {
        return TIMER.getQueue().size();
    }

    static int decodesQueued() {
        return DECODER.getQueue().size();
    }

    /** Files some play still wants decoded. For tests. */
    static int decodesWanted() {
        synchronized (DECODES) {
            return DECODES.size();
        }
    }

    /** Runs as a decode starts. For tests. */
    static volatile Runnable beforeDecode = () -> { };
    /** Getting ready, ready (it plays), or out of time. */
    private final AtomicInteger state = new AtomicInteger(PREPARING);
    /** STARTED is queued for the server: it goes on the client thread, if the play is still current then. */
    private final AtomicBoolean startedQueued = new AtomicBoolean();
    /** STARTED went out (set on the client thread as it goes). */
    private volatile boolean startedSent;
    /** FAILED went or is queued: at most one per play, before or after STARTED. */
    private final AtomicBoolean failed = new AtomicBoolean();
    /** What it's waiting for, to say why if it runs out of time. */
    private volatile String waitingFor = "too many tracks playing at once";
    /** The local time the PLAY's start is at; set once the clock is synced. */
    private volatile long localStart;
    /** When the last frame of the track went to voice chat (System.nanoTime()), or 0 before the first. */
    private volatile long lastFrame;
    /** Until when the mic is still forwarded after the track's last frame (karaoke that ended on its own); 0 if not. */
    private volatile long tailUntil;
    private volatile Thread thread;
    private volatile ScheduledFuture<?> expiry;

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
        Clock clock = SneakySoundClient.CLOCK;
        this.offsetAtPlay = clock.isSynced() ? clock.offset() : null;
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    /** A PLAY that arrived at {@code receivedNanos} (System.nanoTime()). */
    public static void start(long playId, String hash, long startServerNanos, long fromSample, float volume,
                             boolean karaoke, Object connection, long receivedNanos) {
        endedByServer(playId); // every earlier play with this id, running or not, even if this one is turned down
        Playback playback = new Playback(playId, hash, startServerNanos, fromSample, volume, karaoke, connection, receivedNanos);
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
        if (old != null) old.stopByServer(); // a PLAY for the same id in between
        long left = receivedNanos + PREPARE_NANOS - System.nanoTime();
        playback.expiry = TIMER.schedule(playback::expire, Math.max(0, left), TimeUnit.NANOSECONDS);
        try {
            PLAYING.execute(playback);
        } catch (RejectedExecutionException e) {
            synchronized (ENDING) {
                playback.fail("too many tracks playing at once");
                ACTIVE.remove(playId, playback);
                playback.gone = true;
            }
            playback.stop();
        }
    }

    public static void stop(long playId) {
        endedByServer(playId);
    }

    public static void stopAll() {
        synchronized (ENDING) {
            ACTIVE.values().forEach(Playback::stopByServer);
            ACTIVE.clear();
            for (Long id : REPORTING.keySet()) mark(id);
        }
    }

    private void stopByServer() {
        stoppedByServer = true;
        stop();
    }

    private void stop() {
        stopped = true;
        ScheduledFuture<?> e = expiry;
        if (e != null) e.cancel(false);
        PLAYING.remove(this); // still queued: never runs
        Thread t = thread;
        if (t != null) LockSupport.unpark(t);
    }

    /** Not ready in time: said once, whether a play thread had it yet or not. */
    private void expire() {
        synchronized (ENDING) {
            if (!state.compareAndSet(PREPARING, EXPIRED)) return;
            fail(waitingFor);
            ACTIVE.remove(playId, this);
            gone = true;
        }
        stop();
    }

    /** Still the play under its id and not stopped. */
    private boolean current() {
        return !stopped && ACTIVE.get(playId) == this;
    }

    /** The karaoke play whose track is audible right now (a frame went out lately), if any. */
    static Playback karaoke() {
        long now = System.nanoTime();
        for (Playback p : ACTIVE.values()) if (p.karaoke && p.audible(now)) return p;
        return null;
    }

    boolean audible(long now) {
        long last = lastFrame;
        if (last == 0 || !current()) return false;
        if (now - last <= AUDIBLE_NANOS) return true;
        long tail = tailUntil;
        return tail != 0 && now - tail <= 0;
    }

    /** Sends a VOCAL for this play: it goes only if the track is still audible when its turn comes. */
    void sendWhileAudible(byte[] message) {
        send.send(connection, message, () -> audible(System.nanoTime()));
    }

    /** Plays waiting or playing. For tests. */
    static int active() {
        return ACTIVE.size();
    }

    /**
     * Couldn't play, or stopped playing other than at its end: logged, and for karaoke the server is told once (it ends
     * the karaoke and unmutes the singer), before STARTED or after it, unless the server stopped it.
     */
    private void fail(String reason) {
        synchronized (ENDING) { // the claim and the report's registration in one step: a STOP finds one or the other
            if (stopped || gone || !failed.compareAndSet(false, true)) return;
            afterClaim.run();
            SneakySoundClient.LOGGER.warn("Play {} couldn't play: {}", playId, reason);
            // queued now and sent on the client thread: a local stop right after (out of time) doesn't hold it back
            if (karaoke) sendFailed(reason, () -> !stoppedByServer);
        }
    }

    /** With [ENDING] held. */
    private void sendFailed(String reason, BooleanSupplier still) {
        register();
        queue(SneakySoundClient.bytes(SneakySoundClient.FAILED, out -> {
            out.writeLong(playId);
            out.writeUTF(reason);
        }), still);
    }

    /**
     * A karaoke play that ended on its own. Without a frame played that's a failure; with STARTED queued but not out yet
     * (a short or late track ends before the client thread got to it, and STARTED then finds the play gone), FAILED
     * goes instead. The client thread takes them in order, so it goes only if STARTED didn't.
     */
    private void ended() {
        if (stopped) return;
        if (!startedQueued.get()) {
            fail("the track ended before it played");
        } else if (failed.compareAndSet(false, true)) {
            sendFailed("the track ended before it started", () -> !stopped && !stoppedByServer && !startedSent);
        }
    }

    /**
     * Track position (48 kHz samples) at a local time, once the start is known. Overflow-safe: the start is within
     * {@link #MAX_PAST_NANOS} of now, and {@code fromSample} is within the track.
     */
    long positionAt(long localNanos) {
        return fromSample + Math.floorDiv((localNanos - localStart) * 48L, 1_000_000L); // 48 samples per ms
    }

    private long localTimeOf(long sample) {
        return localStart + (sample - fromSample) * 1_000_000_000L / AudioDecoder.RATE;
    }

    @Override
    public void run() {
        if (stopped || state.get() != PREPARING) return;
        thread = Thread.currentThread();
        Decode decode = null;
        Pcm pcm = null;
        try {
            Clock clock = SneakySoundClient.CLOCK;
            // Wait for the file (PLAY may arrive before the last CHUNK) and for a clock sample, until STOP or expiry.
            Path file;
            while ((file = SneakySoundClient.cache.hold(hash)) == null || !clock.isSynced()) {
                if (file != null) SneakySoundClient.cache.release(hash);
                waitingFor = file == null ? "the track isn't here" : "no clock from the server";
                if (stopped) return;
                LockSupport.parkNanos(50_000_000L);
            }
            try {
                // the only use of the server clock: where the start is on ours
                // anchored with the offset the PLAY came with: a sample since (after a wait for the file) doesn't move it
                long now = System.nanoTime();
                long offset = offsetAtPlay != null ? offsetAtPlay : clock.offset();
                long ahead = Math.subtractExact(startServerNanos, Math.addExact(now, offset));
                if (ahead > HORIZON_NANOS - (now - received)) {
                    fail("it starts too far ahead");
                    return;
                }
                if (ahead < -MAX_PAST_NANOS) {
                    fail("it started too long ago");
                    return;
                }
                localStart = now + ahead;
                waitingFor = "the track took too long to load";
                decode = Decode.join(file);
                if (decode == null) {
                    fail("decoder busy");
                    return;
                }
                pcm = decode.await(this);
                if (pcm == null || !state.compareAndSet(PREPARING, READY)) return;
                play(file, pcm);
            } finally {
                SneakySoundClient.cache.release(hash);
            }
        } catch (Exception e) {
            fail("playback failed: " + e.getClass().getSimpleName());
        } finally {
            thread = null;
            if (decode != null) decode.leave();
            synchronized (ENDING) { // its last report registered and out of ACTIVE in one step
                if (karaoke) ended(); // nothing if STARTED went, FAILED did, or STOP came
                ACTIVE.remove(playId, this);
                gone = true;
            }
            ScheduledFuture<?> e = expiry;
            if (e != null) e.cancel(false);
        }
    }

    private void play(Path file, Pcm pcm) {
        if (fromSample >= pcm.length) return; // past the end: nothing to play
        SneakySoundClient.LOGGER.info("Playing {} from sample {}{}", file.getFileName(), fromSample, karaoke ? " (karaoke)" : "");
        VoiceOutput output = VoiceOutput.get();
        if (output == null) {
            fail("Simple Voice Chat isn't running");
            return;
        }
        int slot = claimSlot();
        try {
            play(pcm, output, output.channel(slot));
        } finally {
            releaseSlot(slot);
        }
    }

    private void play(Pcm pcm, VoiceOutput output, Consumer<short[]> channel) {
        if (channel == null) {
            fail("Simple Voice Chat isn't running");
            return;
        }
        // with voice chat off or not connected, SVC takes the frames and plays nothing: karaoke would mute the singer
        // for a track they can't hear
        String notReady = karaoke ? output.notReady() : null;
        if (notReady != null) {
            fail(notReady);
            return;
        }
        long next = Math.max(fromSample, positionAt(System.nanoTime()));
        while (!stopped && next < pcm.length) {
            long due = localTimeOf(next);
            long now = System.nanoTime();
            if (now - due > LATE_NANOS) {
                next = positionAt(now); // late: skip ahead, never drift
                continue;
            }
            // Hand frames over a little early: if voice chat's queue ever runs dry it inserts 100 ms of silence and
            // this play stays that much later for good. The lead is a constant delay, covered by karaoke-latency-ms.
            // STOP wakes it; the wait is at most until the frame is due, within the horizon.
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
            // checked before the frame counts as heard: lost mid-track, the one FAILED that ends it
            notReady = karaoke ? output.notReady() : null;
            if (notReady != null) {
                fail(notReady);
                return;
            }
            channel.accept(frame);
            lastFrame = System.nanoTime();
            if (karaoke && !stopped && !failed.get() && startedQueued.compareAndSet(false, true)) {
                report(SneakySoundClient.bytes(SneakySoundClient.STARTED, out -> out.writeLong(playId)), () -> {
                    if (!current()) return false;
                    startedSent = true;
                    return true;
                });
            }
            next += FRAME;
        }
        if (karaoke && !stopped && next >= pcm.length && lastFrame != 0) tail(output, pcm.length);
    }

    /**
     * The singer hears the track's end a little later than its last frame was handed over (voice chat's buffer, the
     * device) and their mic frame takes one more frame to come: their last notes are still forwarded until then, the
     * output latency and two frames after the end is due. STOP or a disconnect ends it at once (the play isn't
     * current), voice chat stopping within a frame.
     */
    private void tail(VoiceOutput output, long end) {
        long until = localTimeOf(end) + Config.karaokeLatencyMs * 1_000_000L + 2 * FRAME_NANOS;
        tailUntil = until;
        try {
            while (!stopped) {
                long left = until - System.nanoTime();
                if (left <= 0 || output.notReady() != null) return;
                LockSupport.parkNanos(Math.min(left, FRAME_NANOS));
            }
        } finally {
            tailUntil = 0;
        }
    }

    /** One file decoding, or decoded, for the plays that want it; cancelled and let go once none do. */
    private static final class Decode {
        final Path file;
        /** Plays using it; guarded by {@link #DECODES}. */
        int users;
        volatile boolean cancelled;
        final CompletableFuture<Pcm> result = new CompletableFuture<>();
        FutureTask<Void> task;

        private Decode(Path file) {
            this.file = file;
        }

        static Decode join(Path file) {
            synchronized (DECODES) {
                Decode decode = DECODES.get(file);
                if (decode == null || decode.result.isCompletedExceptionally()) {
                    Decode fresh = new Decode(file);
                    fresh.task = new FutureTask<>(fresh::run, null);
                    try {
                        DECODER.execute(fresh.task);
                    } catch (RejectedExecutionException e) {
                        return null; // 8 waiting already
                    }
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
                DECODER.remove(task); // and doesn't hold a place in the queue
                if (result.isDone() && !result.isCompletedExceptionally()) result.join().free();
                else result.cancel(false);
            }
        }

        private void run() {
            try {
                beforeDecode.run();
                Pcm pcm = AudioDecoder.decode(file, AudioDecoder.MAX_SECONDS, () -> cancelled);
                synchronized (DECODES) {
                    if (users == 0) pcm.free();
                    else result.complete(pcm);
                }
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        }

        /** The audio; null if {@code play} stopped, ran out of time or failed (it's told why) first. */
        Pcm await(Playback play) {
            while (!play.stopped) {
                try {
                    return result.get(50_000_000L, TimeUnit.NANOSECONDS);
                } catch (TimeoutException ignored) {
                    // check for STOP or expiry, then wait on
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
