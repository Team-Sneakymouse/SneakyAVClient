package com.sneakyav.client.audio;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;

/**
 * Plays the voices the server hands over from voice chat ("Voices" in docs/companion-protocol.md), on one thread of its
 * own and a sound device of its own, open while it's connected to a server that uses voices. Only that thread touches
 * either; every other one leaves it word. It tells the server whenever it becomes ready or stops being; whatever goes
 * wrong here ends in FAILED or ENGINE (not ready), and the server goes back to voice chat.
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
    /** The thread sleeps this long while there's no server to play for. */
    private static final long AWAY_NANOS = 1_000_000_000L;
    /** The game waits this long for the device to be closed as it exits. */
    private static final long END_MILLIS = 1000;
    /** The player's choice of device is looked at this often. */
    private static final long LOOK_NANOS = 1_000_000_000L;
    /** After a failure the device is opened again after 1 s, and twice as long each time until it lasts {@link #LASTED}. */
    private static final long RETRY_NANOS = 1_000_000_000L;
    private static final long MAX_RETRY_NANOS = 300_000_000_000L;
    private static final long LASTED = 60_000_000_000L;
    /** The server is told this often that voices can play, and which there are; after 6 s without it takes them back. */
    private static final long SAY_NANOS = 2_000_000_000L;
    /** With the game standing still this long nothing reaches the server, which will take the voices back: they end here first. */
    private static final long FROZEN_NANOS = 4_000_000_000L;
    /** Operations waiting; a server that sends more than this engine can take starts over. */
    static final int MAX_WAITING = 4096;
    /** Operations done in one step, so however many wait, the voices playing get their sound in between. */
    private static final int OPERATIONS_PER_STEP = 128;
    /** A voice that isn't heard this long after its start (500 ms) never will be. */
    private static final int SILENT = AudioDecoder.RATE / 2;
    private static final long CLOCK_JUMP_NANOS = 25_000_000L;
    private static final int CLOCK_SMOOTHING = 200;
    /** Volumes are read again this often. */
    private static final long VOLUME_NANOS = 50_000_000L;

    /** The game and voice chat, as the engine needs them. Called on its thread. */
    interface Surroundings {
        /** The sound device voices should play on, empty for the system's default; null while there's none to play on. */
        String device();

        /** How the player has voice chat turn places into sound. */
        default AudioType audioType() {
            return AudioType.NORMAL;
        }

        /** Opens a sound device. Throws {@link IllegalStateException} if it can't be used. */
        Speaker open(String device, AudioType type);

        /** Server time minus System.nanoTime(), or null while it isn't known. */
        Long serverOffset();

        /** The round trip to the server in milliseconds, or -1 while it isn't known. */
        int ping();

        /** The player's volume for a slider, with their overall one; 0 while they'd hear nothing over voice chat. */
        float volume(String slider);

        /** The listener's position, forward and up, or null if there is none. */
        float[] listener();

        /** The network id of whoever's head that is: a sound on them has no direction. -1 if there is none. */
        default int listening() {
            return -1;
        }

        ClipStream.Source file(String hash);

        /** Whether anyone wants to know of sound on this slider: nothing is worked out for the meters otherwise. */
        default boolean metering(String slider) {
            return false;
        }

        /** A block of a voice on {@code slider}, heard at {@code atNanos} with this peak (1 is full scale). */
        default void heard(String slider, float peak, long atNanos) {
        }

        void send(Object connection, byte[] message);

        /** When the game last ran a tick, by {@link #nanoTime}: while it stands still nothing is sent. */
        default long ticked() {
            return nanoTime();
        }

        default long nanoTime() {
            return System.nanoTime();
        }
    }

    /** Where an entity was at two client ticks. */
    private record Moving(double x0, double y0, double z0, double x, double y, double z, long at) {
    }

    private record Heard(float peak, long atNanos) {
    }

    private static final class Voice {
        final VoiceOps.Play play;
        VoiceOps.Place place;
        float level;
        /** A LEVEL before the hand-over, from {@link #level} and the frame it came at. */
        VoiceOps.Level ramp;
        long rampAt;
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
        /** What its blocks will be heard as, while it isn't playing yet: null once it is. */
        List<Heard> unstarted;
        boolean filled;
        /** Fades out what's with the speaker already: from frame {@link #outAt}, from how loud it was then. */
        long outAt = Long.MAX_VALUE;
        int outFrames;
        float outFrom = 1f;
        float outGain = 1f;

        Voice(VoiceOps.Play play) {
            this.play = play;
            place = play.place();
            level = play.level();
        }

        /** How loud it is at a frame, before it's handed over: a ramp runs though it isn't heard yet. */
        float levelAt(long frame) {
            if (ramp == null) return level;
            long left = Math.min(rampLeft(frame), frames(ramp.rampMillis()));
            return left <= 0 ? ramp.level() : ramp.level() + (level - ramp.level()) * left / frames(ramp.rampMillis());
        }

        long rampLeft(long frame) {
            return ramp == null ? 0 : rampAt + frames(ramp.rampMillis()) - frame;
        }

        /** Ends what's queued too, from {@code at} on, unless it ends sooner already. */
        void fadeOut(long at, int frames) {
            if (outAt != Long.MAX_VALUE && at + frames >= outAt + outFrames) return;
            outAt = at;
            outFrames = frames;
            outFrom = outGain;
        }

        /** False once it has faded out. */
        boolean fading(long now) {
            if (now < outAt) return true;
            if (now >= outAt + outFrames) return false;
            float gain = outFrom * (1f - (float) (now - outAt) / outFrames);
            if (gain != outGain) out.gain(gain);
            outGain = gain;
            return true;
        }

        void close() {
            if (stream != null) stream.close();
            if (out != null) out.close();
        }
    }

    private final Surroundings around;
    private volatile Thread thread;
    private volatile boolean ending;
    private final Object lock = new Object();
    // word from other threads, guarded by lock
    private final ArrayDeque<VoiceOps.Op> waiting = new ArrayDeque<>();
    private Object session;
    private boolean newSession;
    private boolean dropVoices;
    private boolean tooMany;
    private boolean asked;

    private final Map<Integer, Moving> entities = new ConcurrentHashMap<>();
    private volatile Set<Integer> watched = Set.of();

    // the engine thread's from here on
    private Object connection;
    private Speaker speaker;
    private volatile String notReady = "no sound device yet";
    private boolean announced;
    private long saidAt;
    private boolean saidPing;
    /** The device and audio type that were asked for, when it was opened, and when those choices were last looked at. */
    private String device;
    private AudioType type;
    private long openedAt;
    private long lookedAt;
    private long openAt;
    private long pause = RETRY_NANOS / 2;
    private final Map<Integer, Voice> voices = new HashMap<>();
    private final long[] clock = new long[31];
    private int clocks;
    /** Device clock minus System.nanoTime(). */
    private long deviceOffset;
    private final Map<String, Float> volumes = new HashMap<>();
    private long volumesAt;
    private final float[] block = new float[VoiceTrack.BLOCK];
    /** The listener as of this step, or null. */
    private float[] ears;

    VoiceEngine(Surroundings around) {
        this.around = around;
    }

    // ---- from other threads

    private void wake() {
        LockSupport.unpark(thread);
    }

    /** Starts the engine's thread. Without it, as in tests, {@link #step} does the work. */
    synchronized void begin() {
        if (thread != null) return;
        Thread t = new Thread(this::loop, "SneakyAVClient voices");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        thread = t;
        t.start();
    }

    /** The game is closing: waits a moment for the device to be closed. */
    void end() {
        ending = true;
        Thread t = thread;
        if (t == null) return;
        wake();
        try {
            t.join(END_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** WELCOME: a new session on {@code connection}. */
    void welcomed(Object connection) {
        session(connection);
    }

    void disconnected() {
        session(null);
    }

    private void session(Object connection) {
        synchronized (lock) {
            waiting.clear();
            dropVoices = tooMany = asked = false;
            session = connection;
            newSession = true;
        }
        wake();
    }

    /** WELCOME again in the same session: the server may not know how things are here. */
    void asked(Object connection) {
        synchronized (lock) {
            if (connection == session) asked = true;
        }
        wake();
    }

    void operations(List<VoiceOps.Op> ops, Object connection) {
        synchronized (lock) {
            if (connection == null || connection != session) return;
            for (VoiceOps.Op op : ops) {
                boolean full = waiting.size() >= MAX_WAITING;
                if (full || op instanceof VoiceOps.Reset) {
                    // either way every voice ends, so nothing before this matters any more
                    waiting.clear();
                    dropVoices = true;
                    tooMany |= full;
                    if (full) break;
                } else {
                    waiting.add(op);
                }
            }
        }
        wake();
    }

    /** Null while voices can play here; otherwise why not. */
    String notReady() {
        return notReady;
    }

    /** Entities whose positions are wanted ({@link #entityAt}). */
    Set<Integer> watched() {
        return watched;
    }

    /** Where an entity is this client tick. */
    void entityAt(int id, double[] at) {
        Moving before = entities.get(id);
        entities.put(id, before == null ? new Moving(at[0], at[1], at[2], at[0], at[1], at[2], around.nanoTime())
                : new Moving(before.x, before.y, before.z, at[0], at[1], at[2], around.nanoTime()));
    }

    // ---- the engine's thread

    private void loop() {
        while (!ending) {
            step();
            boolean more;
            synchronized (lock) {
                more = newSession || !waiting.isEmpty();
            }
            if (!more) LockSupport.parkNanos(this, connection == null ? AWAY_NANOS : voices.isEmpty() ? IDLE_NANOS : STEP_NANOS);
        }
        connection = null;
        shut("closing");
    }

    /**
     * Takes the word left for it, what ends voices first, looks after the device, then moves every voice on. Nothing
     * gets past it.
     */
    void step() {
        boolean fresh, drop, flooded, tell;
        List<VoiceOps.Op> ops = new ArrayList<>();
        Object current;
        synchronized (lock) {
            fresh = newSession;
            drop = dropVoices;
            flooded = tooMany;
            tell = asked || fresh;
            current = session;
            newSession = dropVoices = tooMany = asked = false;
            while (ops.size() < OPERATIONS_PER_STEP && !waiting.isEmpty()) ops.add(waiting.remove());
        }
        announced = false;
        try {
            if (fresh || drop) dropAll();
            if (fresh) {
                connection = current;
                openAt = lookedAt = volumesAt = around.nanoTime();
                volumes.clear();
            }
            if (!voices.isEmpty() && around.nanoTime() - around.ticked() > FROZEN_NANOS) {
                AudioModule.LOGGER.info("The game stands still: voices go back to voice chat");
                dropAll();
            }
            if (flooded && speaker != null) {
                AudioModule.LOGGER.warn("The server sent more for voices than can be done: starting over with them");
                around.send(connection, VoiceOps.engine(false, "too much at once", around.ping(), List.of()));
                announce();
            }
            device();
            if (!announced && (tell || speaker != null && (around.nanoTime() - saidAt >= SAY_NANOS || !saidPing && around.ping() >= 0))) announce();
            for (VoiceOps.Op op : ops) apply(op);
            if (speaker == null) return;
            readClock();
            if (!voices.isEmpty()) play();
        } catch (Exception | LinkageError e) {
            AudioModule.LOGGER.warn("Voices stopped, back to voice chat for them", e);
            failed("an error");
        }
    }

    /** Opens the device while there's a server to play for, and follows the player's choice of it and of the audio type. */
    private void device() {
        if (connection == null) {
            if (speaker != null) shut("not connected");
            return;
        }
        long now = around.nanoTime();
        if (speaker != null && !speaker.connected()) {
            failed("the sound device is gone");
        }
        if (now - lookedAt >= LOOK_NANOS) {
            lookedAt = now;
            if (!Objects.equals(around.device(), device) || around.audioType() != type) {
                if (speaker != null) shut("changing the sound device");
                openAt = now; // also if the last one was to be tried again later: this one may work
                pause = RETRY_NANOS / 2;
            }
        }
        if (speaker != null || now - openAt < 0) return;
        device = around.device();
        type = around.audioType();
        openedAt = lookedAt = now;
        if (device == null) {
            notReady = "voice chat isn't there";
            openAt = now + LOOK_NANOS;
            return;
        }
        try {
            speaker = around.open(device, type);
        } catch (Exception | LinkageError e) {
            AudioModule.LOGGER.info("Voices stay on voice chat: {}", e.toString()); // what went wrong stays in the log here
            failed("can't use this sound device");
            return;
        }
        AudioModule.LOGGER.info("Voices can play here");
        clocks = 0;
        notReady = null;
        announce();
    }

    /** The device is no use: closed, and opened again in a while. */
    private void failed(String reason) {
        shut(reason);
        long now = around.nanoTime();
        pause = now - openedAt > LASTED ? RETRY_NANOS : Math.min(MAX_RETRY_NANOS, pause * 2);
        openAt = now + pause;
    }

    /** Ends every voice and closes the device, whatever fails on the way. */
    private void shut(String reason) {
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
            AudioModule.LOGGER.warn("Couldn't clean up a voice: {}", e.toString());
        }
    }

    private void announce() {
        if (connection == null) return;
        announced = true;
        saidAt = around.nanoTime();
        int ping = around.ping();
        saidPing = ping >= 0;
        around.send(connection, VoiceOps.engine(speaker != null, notReady == null ? "" : notReady, ping, voices.keySet()));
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
                long now = now();
                int ramp = frames(level.rampMillis());
                if (voice.track == null) {
                    voice.level = voice.levelAt(now);
                    voice.ramp = level;
                    voice.rampAt = now;
                } else {
                    // what's with the speaker already (120 ms) stays as it is; before the start, that's no reason to end later
                    long gone = Math.min(ramp, voice.startFrame - now);
                    voice.track.level(level.level(), gone <= 0 ? ramp : (int) Math.max(Math.min(ramp, VoiceTrack.BLOCK), ramp - gone));
                }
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
            long at = frameAt(stop.atNanos());
            // to the sample in what isn't queued yet; else the speaker fades what is
            if (at >= voice.nextFrame) voice.track.stop(at, frames(stop.fadeMillis()));
            else voice.fadeOut(Math.max(at, now()), frames(stop.fadeMillis()));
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
        clock[clocks % clock.length] = device - (before + (around.nanoTime() - before) / 2);
        if (++clocks == 3 * clock.length) clocks -= clock.length; // counts no further: only whether it's full matters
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
        if (around.nanoTime() - volumesAt >= VOLUME_NANOS) {
            volumes.clear();
            volumesAt = around.nanoTime();
        }
        float[] listener = around.listener();
        ears = listener;
        if (listener != null) speaker.listener(listener);
        for (Voice voice : List.copyOf(voices.values())) {
            boolean on = false;
            try {
                on = voice.track == null ? ready(voice) : sound(voice, listener != null);
            } catch (RuntimeException e) {
                AudioModule.LOGGER.info("Can't play {}: {}", voice.play.hash(), e.toString());
                fail(voice.play.voice(), VoiceOps.OTHER, "the sound device can't play it");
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
        voice.track = new VoiceTrack(voice.stream, voice.levelAt(start), start, frames(voice.start.fadeMillis()));
        if (voice.rampLeft(start) > 0) voice.track.level(voice.ramp.level(), (int) voice.rampLeft(start));
        if (voice.stop != null) voice.track.stop(frameAt(voice.stop.atNanos()), frames(voice.stop.fadeMillis()));
        voice.startFrame = start;
        voice.nextFrame = start;
        voice.unstarted = new ArrayList<>();
        fill(voice, place(voice));
        if (start - now() < TOO_LATE) { // that took too long
            fail(id, VoiceOps.LATE, "too busy to start it in time");
            return false;
        }
        voice.out.start(start);
        return true;
    }

    private boolean undecodable(Voice voice) {
        java.io.IOException failure = voice.stream.failure();
        if (failure == null) return false;
        AudioModule.LOGGER.info("Can't play {}: {}", voice.play.hash(), failure.toString());
        // only what kind of failure: an error's own words can name folders on this computer
        if (failure instanceof ClipStream.NoFile) fail(voice.play.voice(), VoiceOps.NO_FILE, "not in the cache");
        else if (failure instanceof ClipStream.NoRoom) fail(voice.play.voice(), VoiceOps.FULL, "no memory left for it");
        else fail(voice.play.voice(), VoiceOps.UNPLAYABLE, "can't be decoded");
        return true;
    }

    /** Keeps a voice going. False once it's over. */
    private boolean sound(Voice voice, boolean heard) {
        long now = now();
        if (undecodable(voice) || !voice.fading(now)) return false;
        boolean placed = place(voice) && heard;
        if (!voice.saidPlaying && now >= voice.startFrame) {
            if (voice.out.started()) {
                voice.saidPlaying = true;
                meterStarted(voice);
                around.send(connection, VoiceOps.playing(voice.play.voice()));
            } else if (now - voice.startFrame > SILENT) {
                fail(voice.play.voice(), VoiceOps.OTHER, "the sound device doesn't play it");
                return false;
            }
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
            if (heard) meter(voice);
            voice.nextFrame += VoiceTrack.BLOCK;
        }
    }

    /**
     * What the block just queued will be heard as: nothing of it out of range, which counts as not arriving. Whatever
     * goes wrong here only loses the meter, never the voice.
     */
    private void meter(Voice voice) {
        try {
            if (!around.metering(voice.play.slider())) return;
            float near = nearness(voice);
            if (near <= 0) return;
            float peak = 0;
            for (float sample : block) peak = Math.max(peak, Math.abs(sample));
            Heard level = new Heard(peak * voice.outGain * near, Speaker.nanos(voice.nextFrame) - deviceOffset);
            if (voice.unstarted != null) voice.unstarted.add(level);
            else around.heard(voice.play.slider(), level.peak(), level.atNanos());
        } catch (Throwable e) {
            // nothing to do
        }
    }

    /** What was queued before it played is only reported once it does: one closed before that is never heard. */
    private void meterStarted(Voice voice) {
        List<Heard> held = voice.unstarted;
        voice.unstarted = null;
        if (held == null) return;
        try {
            for (Heard level : held) around.heard(voice.play.slider(), level.peak(), level.atNanos());
        } catch (Throwable e) {
            // as in meter()
        }
    }

    /** How much distance leaves of it, as the speaker does it: in a straight line to nothing at its range. */
    private float nearness(Voice voice) {
        VoiceOps.Place place = voice.place;
        if (place.kind() == VoiceOps.Place.Kind.FLAT || onListener(place) || ears == null || !(place.range() > 0)) return 1f;
        double x = place.x(), y = place.y(), z = place.z();
        if (place.kind() == VoiceOps.Place.Kind.ENTITY) {
            Moving m = entities.get(place.entity());
            if (m == null) return 0f;
            x = m.x;
            y = m.y;
            z = m.z;
        }
        double distance = Math.sqrt((x - ears[0]) * (x - ears[0]) + (y - ears[1]) * (y - ears[1]) + (z - ears[2]) * (z - ears[2]));
        return (float) Math.max(0, 1 - distance / place.range());
    }

    /** As voice chat does: on the listener's own head it's heard flat, not from where the head was a moment ago. */
    private boolean onListener(VoiceOps.Place place) {
        return place.kind() == VoiceOps.Place.Kind.ENTITY && place.entity() == around.listening();
    }

    /** Puts a voice where it's heard from. False if that isn't known: an entity that was never here. */
    private boolean place(Voice voice) {
        VoiceOps.Place place = voice.place;
        if (onListener(place)) {
            voice.out.flat();
            return true;
        }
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
