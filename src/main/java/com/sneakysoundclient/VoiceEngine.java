package com.sneakysoundclient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Plays the voices the server hands over from voice chat ("Voices" in docs/companion-protocol.md), on one thread of its
 * own. Every other thread only leaves it work ({@link #later}). It plays while Minecraft has its sound device open
 * ({@link #deviceOpened}, {@link #deviceClosing}) and tells the server whenever that changes; whatever goes wrong here
 * ends in FAILED or ENGINE (not ready), and the server goes back to voice chat.
 */
final class VoiceEngine {

    static final int MAX_VOICES = 32;
    /** A voice is READY with this much decoded: half a second. */
    static final int PREPARED = AudioDecoder.RATE / 2;
    /** A START this close (20 ms) can't be met any more. */
    static final int TOO_LATE = AudioDecoder.RATE / 50;
    /** A voice is handed to the speaker this long before it starts (200 ms). */
    private static final int HAND_OVER = AudioDecoder.RATE / 5;
    /** After running dry, sound goes on this much later (60 ms). */
    private static final int RESUME = AudioDecoder.RATE * 60 / 1000;
    /** Silence in place of what wasn't decoded in time, before the voice is given up (2 s). */
    private static final int MAX_MISSING = 2 * AudioDecoder.RATE;
    private static final long STEP_NANOS = 5_000_000L;
    private static final long IDLE_NANOS = 50_000_000L;
    static final long CLOSE_MILLIS = 1000;
    private static final long CLOCK_JUMP_NANOS = 25_000_000L;
    private static final int CLOCK_SMOOTHING = 200;
    /** Volumes are read again after this many steps. */
    private static final int VOLUME_STEPS = 10;

    /** The game and voice chat, as the engine needs them. Called on its thread. */
    interface Surroundings {
        /** Server time minus System.nanoTime(), or null while it isn't known. */
        Long serverOffset();

        /** The player's volume for a slider, with their overall one; 0 while they'd hear nothing over voice chat. */
        float volume(String slider);

        /** The listener's position, forward and up, or null if there is none. */
        float[] listener();

        ClipStream.Source file(String hash);

        void send(Object connection, byte[] message);

        default long nanoTime() {
            return System.nanoTime();
        }
    }

    /** Where an entity was at two client ticks. */
    private record Moving(double x0, double y0, double z0, double x, double y, double z, long at) {
    }

    private static final class Voice {
        final VoiceOps.Play play;
        VoiceOps.Place place;
        float level;
        /** A LEVEL between START and the hand-over. */
        VoiceOps.Level ramp;
        ClipStream stream;
        boolean saidReady;
        VoiceOps.Start start;
        VoiceOps.Stop stop;
        // once handed to the speaker
        Speaker.Voice out;
        VoiceTrack track;
        long startFrame;
        long nextFrame;
        boolean saidPlaying;
        boolean filled;

        Voice(VoiceOps.Play play) {
            this.play = play;
            place = play.place();
            level = play.level();
        }

        void close() {
            if (stream != null) stream.close();
            if (out != null) out.close();
        }
    }

    private final Surroundings around;
    private final ConcurrentLinkedQueue<Runnable> work = new ConcurrentLinkedQueue<>();
    private volatile Thread thread;
    /** The speaker couldn't be closed in time: the device is gone, so nothing of it may be touched. */
    private volatile boolean lost;
    private final Map<Integer, Moving> entities = new ConcurrentHashMap<>();
    private volatile Set<Integer> watched = Set.of();

    // the engine thread's from here on
    private volatile Object connection;
    private Speaker speaker;
    private String notReady = "Minecraft's sound isn't running";
    private final Map<Integer, Voice> voices = new HashMap<>();
    private final long[] clock = new long[31];
    private int clocks;
    /** Device clock minus System.nanoTime(). */
    private long deviceOffset;
    private final Map<String, Float> volumes = new HashMap<>();
    private int steps;
    private final float[] block = new float[VoiceTrack.BLOCK];

    VoiceEngine(Surroundings around) {
        this.around = around;
    }

    // ---- from other threads

    /** Runs {@code task} on the engine's thread, in order. */
    private void later(Runnable task) {
        if (lost) return;
        work.add(task);
        LockSupport.unpark(thread);
    }

    /** Starts the engine's thread. Without it, as in tests, {@link #step} does the work. */
    synchronized void begin() {
        if (thread != null) return;
        Thread t = new Thread(this::loop, "SneakySoundClient voices");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        thread = t;
        t.start();
    }

    /** Minecraft has opened a sound device; {@code opener} makes a speaker on it. */
    void deviceOpened(java.util.function.Supplier<Speaker> opener) {
        later(() -> open(opener));
    }

    /** Voices can't play here, whatever the device. */
    void unavailable(String reason) {
        later(() -> close(reason));
    }

    /**
     * Minecraft is about to close its sound device: returns once nothing here uses it any more, or after a second, when
     * the engine's thread won't touch it again.
     */
    void deviceClosing() {
        if (thread == null) return;
        CountDownLatch closed = new CountDownLatch(1);
        later(() -> {
            close("Minecraft's sound is restarting");
            closed.countDown();
        });
        try {
            if (closed.await(CLOSE_MILLIS, TimeUnit.MILLISECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        lost = true;
        Object to = connection;
        if (to != null) around.send(to, VoiceOps.engine(false, "stuck")); // the engine's thread can't say it any more
        SneakySoundClient.LOGGER.warn("Voices didn't let go of the sound device in time: they're off until the game restarts");
    }

    /** WELCOME: a new session on {@code connection}. */
    void welcomed(Object connection) {
        later(() -> {
            dropAll();
            this.connection = connection;
            announce();
        });
    }

    void disconnected() {
        later(() -> {
            dropAll();
            connection = null;
        });
    }

    void operations(List<VoiceOps.Op> ops, Object connection) {
        later(() -> {
            if (connection != null && connection == this.connection) ops.forEach(this::apply);
        });
    }

    /** Entities whose positions are wanted ({@link #entityAt}). */
    Set<Integer> watched() {
        return watched;
    }

    /** Where an entity is this client tick; null if it isn't there. */
    void entityAt(int id, double[] at) {
        if (at == null) {
            entities.remove(id);
            return;
        }
        Moving before = entities.get(id);
        entities.put(id, before == null ? new Moving(at[0], at[1], at[2], at[0], at[1], at[2], around.nanoTime())
                : new Moving(before.x, before.y, before.z, at[0], at[1], at[2], around.nanoTime()));
    }

    // ---- the engine's thread

    private void loop() {
        while (!lost) {
            step();
            if (work.isEmpty()) LockSupport.parkNanos(this, voices.isEmpty() ? IDLE_NANOS : STEP_NANOS);
        }
    }

    /** Does the work left for it, then moves every voice on. Nothing gets past it. */
    void step() {
        for (Runnable task = work.poll(); task != null; task = work.poll()) {
            if (lost) return;
            try {
                task.run();
            } catch (Exception | LinkageError e) {
                broken(e);
            }
        }
        if (speaker == null || lost) return;
        try {
            readClock();
            if (!voices.isEmpty()) play();
        } catch (Exception | LinkageError e) {
            broken(e);
        }
    }

    private void broken(Throwable e) {
        SneakySoundClient.LOGGER.warn("Voices stopped, back to voice chat for them", e);
        close("an error");
    }

    private void open(java.util.function.Supplier<Speaker> opener) {
        close("opening");
        String reason = null;
        try {
            speaker = opener.get();
            SneakySoundClient.LOGGER.info("Voices can play on Minecraft's sound device");
        } catch (Exception | LinkageError e) {
            reason = "can't use this sound device"; // what went wrong stays in the log here
            SneakySoundClient.LOGGER.info("Voices stay on voice chat: {}", e.toString());
        }
        clocks = 0;
        notReady = reason;
        announce();
    }

    /** Ends every voice and lets go of the sound device, whatever fails on the way. */
    private void close(String reason) {
        Speaker old = speaker;
        speaker = null;
        notReady = reason;
        dropAll();
        if (old == null) return;
        quietly(old::close);
        announce();
    }

    private static void quietly(Runnable task) {
        try {
            task.run();
        } catch (Exception | LinkageError e) {
            SneakySoundClient.LOGGER.warn("Couldn't clean up a voice: {}", e.toString());
        }
    }

    private void announce() {
        if (connection != null && !lost) around.send(connection, VoiceOps.engine(speaker != null, notReady == null ? "" : notReady));
    }

    private void dropAll() {
        List<Voice> all = new ArrayList<>(voices.values());
        voices.clear();
        watch();
        all.forEach(voice -> quietly(voice::close));
    }

    private void apply(VoiceOps.Op op) {
        switch (op) {
            case VoiceOps.Play play -> prepare(play);
            case VoiceOps.Start start -> {
                Voice voice = voices.get(start.voice());
                if (voice != null && voice.start == null) voice.start = start;
            }
            case VoiceOps.Stop stop -> {
                Voice voice = voices.get(stop.voice());
                if (voice != null) stop(voice, stop);
            }
            case VoiceOps.Level level -> {
                Voice voice = voices.get(level.voice());
                if (voice == null || !(level.level() >= 0 && level.level() <= 1)) return;
                if (voice.track != null) voice.track.level(level.level(), frames(level.rampMillis()));
                else if (voice.start == null) voice.level = level.level();
                else voice.ramp = level; // starts in a moment: it fades from there
            }
            case VoiceOps.Move move -> {
                Voice voice = voices.get(move.voice());
                if (voice == null || !move.place().valid()) return;
                voice.place = move.place();
                watch();
            }
            case VoiceOps.Reset reset -> dropAll();
        }
    }

    private void prepare(VoiceOps.Play play) {
        Voice old = voices.remove(play.voice());
        if (old != null) old.close();
        if (speaker == null) {
            fail(play.voice(), VoiceOps.NO_ENGINE, Objects.requireNonNullElse(notReady, ""));
        } else if (!play.valid()) {
            fail(play.voice(), VoiceOps.OTHER, "a PLAY that makes no sense");
        } else if (voices.size() >= MAX_VOICES) {
            fail(play.voice(), VoiceOps.FULL, MAX_VOICES + " voices already");
        } else {
            voices.put(play.voice(), new Voice(play));
        }
        watch();
    }

    private void stop(Voice voice, VoiceOps.Stop stop) {
        // before it's heard at all: nothing of it is, though its first blocks may be queued already
        boolean unheard = voice.track != null && now() < voice.startFrame && frameAt(stop.atNanos()) <= voice.startFrame;
        if (voice.track != null && !unheard) {
            voice.track.stop(Math.max(voice.nextFrame, frameAt(stop.atNanos())), frames(stop.fadeMillis()));
        } else if (unheard || voice.start == null || stop.atNanos() - voice.start.atNanos() <= 0 || frameAt(stop.atNanos()) <= now()) {
            voices.remove(voice.play.voice());
            voice.close();
            watch();
        } else {
            voice.stop = stop;
        }
    }

    private void fail(int voice, int code, String reason) {
        around.send(connection, VoiceOps.failed(voice, code, reason));
    }

    private static int frames(int millis) {
        return (int) (Math.max(0L, Math.min(60_000L, millis)) * AudioDecoder.RATE / 1000);
    }

    private void watch() {
        Set<Integer> now = new HashSet<>();
        for (Voice voice : voices.values()) if (voice.place.kind() == VoiceOps.Place.Kind.ENTITY) now.add(voice.place.entity());
        if (!now.equals(watched)) watched = Set.copyOf(now);
        entities.keySet().retainAll(now);
    }

    /**
     * The device's clock goes forward a whole buffer at a time (some 20 ms), so a reading is off by up to half of one
     * either way: the middle one of the last few, smoothed over about a second. Two sound cards drift apart by far less
     * than that follows. Anything bigger is a device that stood still, and counts at once.
     */
    private void readClock() {
        long before = around.nanoTime();
        long device = speaker.nanos();
        clock[clocks++ % clock.length] = device - (before + (around.nanoTime() - before) / 2);
        long[] sorted = Arrays.copyOf(clock, Math.min(clocks, clock.length));
        Arrays.sort(sorted);
        long middle = sorted[sorted.length / 2];
        long off = middle - deviceOffset;
        deviceOffset = clocks <= clock.length || Math.abs(off) > CLOCK_JUMP_NANOS ? middle : deviceOffset + off / CLOCK_SMOOTHING;
    }

    private long now() {
        if (clocks == 0) readClock();
        return Speaker.frame(around.nanoTime() + deviceOffset);
    }

    /** The device frame heard at a server time. */
    private long frameAt(long serverNanos) {
        Long offset = around.serverOffset();
        return Speaker.frame(serverNanos - (offset == null ? 0 : offset) + deviceOffset);
    }

    /** Where on its timeline a voice is at a device frame. */
    private long indexAt(Voice voice, long frame) {
        return voice.play.anchorSample() + frame - frameAt(voice.play.anchorNanos());
    }

    private void play() {
        if (around.serverOffset() == null) return; // no PONG yet
        if (steps++ % VOLUME_STEPS == 0) volumes.clear();
        float[] listener = around.listener();
        if (listener != null) speaker.listener(listener);
        for (Voice voice : List.copyOf(voices.values())) {
            if (lost) return;
            boolean on = false;
            try {
                on = voice.track == null ? ready(voice) : sound(voice, listener != null);
            } finally {
                if (!on) {
                    voices.remove(voice.play.voice());
                    voice.close();
                    watch();
                }
            }
        }
    }

    /** Gets a voice ready, and hands it to the speaker shortly before it starts. False if that's the end of it. */
    private boolean ready(Voice voice) {
        int id = voice.play.voice();
        long now = now();
        long index = indexAt(voice, now);
        if (voice.stream == null) voice.stream = new ClipStream(voice.play, around.file(voice.play.hash()), index).begin();
        if (undecodable(voice)) return false;
        voice.stream.advance(index);
        boolean ready = voice.stream.ready(index, PREPARED);
        if (ready && !voice.saidReady) {
            voice.saidReady = true;
            around.send(connection, VoiceOps.ready(id));
        }
        if (voice.start == null) return true;
        long start = frameAt(voice.start.atNanos());
        if (start - now < TOO_LATE) {
            fail(id, VoiceOps.LATE, ready ? "START came too late" : "not decoded in time");
            return false;
        }
        if (!ready || start - now > HAND_OVER) return true;
        voice.out = speaker.open();
        if (voice.out == null) {
            fail(id, VoiceOps.FULL, "no sound source free");
            return false;
        }
        voice.track = new VoiceTrack(voice.stream, voice.level, start, frames(voice.start.fadeMillis()));
        if (voice.ramp != null) voice.track.level(voice.ramp.level(), frames(voice.ramp.rampMillis()));
        if (voice.stop != null) voice.track.stop(frameAt(voice.stop.atNanos()), frames(voice.stop.fadeMillis()));
        voice.startFrame = start;
        voice.nextFrame = start;
        fill(voice, place(voice));
        voice.out.start(start);
        return true;
    }

    private boolean undecodable(Voice voice) {
        java.io.IOException failure = voice.stream.failure();
        if (failure == null) return false;
        SneakySoundClient.LOGGER.info("Can't play {}: {}", voice.play.hash(), failure.toString());
        // only what kind of failure: an error's own words can name folders on this computer
        if (failure instanceof ClipStream.NoFile) fail(voice.play.voice(), VoiceOps.NO_FILE, "not in the cache");
        else fail(voice.play.voice(), VoiceOps.UNPLAYABLE, "can't be decoded");
        return true;
    }

    /** Keeps a voice going. False once it's over. */
    private boolean sound(Voice voice, boolean heard) {
        long now = now();
        if (undecodable(voice)) return false;
        boolean placed = place(voice) && heard;
        if (!voice.saidPlaying && now >= voice.startFrame) {
            voice.saidPlaying = true;
            around.send(connection, VoiceOps.playing(voice.play.voice()));
        }
        if (voice.out.dry()) {
            if (voice.filled) return false;
            // the computer was too busy: on from a little later, where the timeline is by then
            long on = Math.max(voice.nextFrame, now + RESUME);
            voice.nextFrame = on;
            fill(voice, placed);
            voice.out.start(on);
        } else {
            fill(voice, placed);
        }
        if (voice.track.missing() > MAX_MISSING) {
            fail(voice.play.voice(), VoiceOps.OTHER, "can't decode it fast enough");
            return false;
        }
        return true;
    }

    private void fill(Voice voice, boolean heard) {
        float volume = heard ? voice.play.gain() * volumes.computeIfAbsent(voice.play.slider(), around::volume) : 0f;
        for (int room = voice.filled ? 0 : voice.out.room(); room > 0; room--) {
            if (!voice.track.fill(block, voice.nextFrame, indexAt(voice, voice.nextFrame), volume)) {
                voice.filled = true;
                return;
            }
            voice.out.queue(block);
            voice.nextFrame += VoiceTrack.BLOCK;
        }
    }

    /** Puts a voice where it's heard from. False if that isn't known: an entity that isn't here. */
    private boolean place(Voice voice) {
        VoiceOps.Place place = voice.place;
        switch (place.kind()) {
            case FLAT -> voice.out.flat();
            case POINT -> voice.out.at(place.x(), place.y(), place.z(), place.range());
            case ENTITY -> {
                Moving m = entities.get(place.entity());
                if (m == null) return false;
                // between its last two ticks, so it glides rather than hops
                double part = Math.max(0, Math.min(1, (around.nanoTime() - m.at) / 50e6));
                voice.out.at(m.x0 + (m.x - m.x0) * part, m.y0 + (m.y - m.y0) * part, m.z0 + (m.z - m.z0) * part, place.range());
            }
        }
        return true;
    }
}
