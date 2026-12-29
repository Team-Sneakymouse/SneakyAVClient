package com.sneakyav.client.voice;

import com.sneakyav.client.api.VoiceAddon;
import com.sneakyav.client.audio.AudioType;
import com.sneakyav.client.audio.Speaker;
import com.sneakyav.protocol.VoicePacket;
import org.concentus.OpusDecoder;
import org.concentus.OpusException;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;

/** Plays everyone's voices, each from where they stand, on a thread and sound context of its own. */
final class VoicePlayer implements AutoCloseable {
    /** What it asks the game, from its own thread. */
    interface Surroundings {
        /** Where the player hears from: position, forward and up, three each; null outside a world. */
        float[] ears();

        /** The sound device's name, empty = the system's default. */
        String device();

        AudioType audioType();

        /** Minecraft's Master Volume, 0 to 1. It is over everything played here. */
        float master();

        /** Not known yet whose number that is: it's held back until it is. */
        float UNKNOWN = -1;

        /** How loud a speaker or sound is played, by its number: 1 = as it is, more is louder. */
        float volume(int speaker);

        /** Whether that number is a sound of the server's rather than someone's voice. */
        boolean sound(int speaker);

        /** The volume of the server's sounds on {@code slider}. */
        float volume(String slider);

        /** Where the entity is that a sound was put on, or null if it isn't here. */
        double[] entity(int speaker);

        /** There is sound from this speaker or sound, whatever its volume. */
        void heard(int speaker);

        /** If it's the player's own voice, out of somebody else: whether it isn't to be heard. {@code from} null = from everywhere. */
        default boolean ownVoice(int speaker, short[] pcm, VoiceAddon.Place from) {
            return false;
        }

        /** Not muffled and without echo, though it has a place. */
        float AS_IT_IS = -1;

        /** Walls between the player and a speaker or sound that has a place, 0 = none, see {@link Acoustics#walls}; or {@link #AS_IT_IS}. */
        default float walls(int speaker) {
            return 0;
        }

        /** How the room echoes that the player is in. */
        default Speaker.Room room() {
            return Speaker.Room.NONE;
        }

        Speaker open(String device, AudioType type);
    }

    /** Blocks kept queued on the device: enough for a slow moment of the game, and at most 60 ms of delay. */
    static final int AHEAD = 3;
    private static final int DEVICE_BLOCKS = 6;
    private static final long IDLE_NANOS = 3_000_000_000L, RETRY_NANOS = 2_000_000_000L;

    private final Surroundings game;
    /** More than a second of a crowd; what a server sends beyond that is dropped. */
    static final int MOST_ARRIVED = 2048, MOST_SPEAKERS = 96;
    /** What is said or played before its number is known waits this long for it, and is silent after that. */
    private static final long HELD_NANOS = 500_000_000L;
    /** What the mod plays itself starts this many blocks late, as with Simple Voice Chat: enough for a slow moment. */
    static final int LOCAL_DELAY = 5;
    private static final long UNUSED_NANOS = 60_000_000_000L, NO_VOICE_NANOS = 1_000_000_000L;

    private record Arrived(int session, VoicePacket.Entry entry) { }

    private final ArrayBlockingQueue<Arrived> arrived = new ArrayBlockingQueue<>(MOST_ARRIVED);
    /** The voice session played now; what comes from an earlier one isn't. */
    private volatile int session;
    private int playing;
    private final Map<Integer, Stream> streams = new HashMap<>();
    /** The recording to play, and the one that is being played. */
    private volatile Own own;
    private Own playingOwn;
    private long usedAt;
    private volatile boolean closed;
    private Speaker speaker;
    private String device;
    private AudioType type;
    private long retryAt;

    /** How loud a speaker's last frame was, before any volume, how much of it reaches the player, and when it was queued. */
    private record Played(float db, float near, long at) { }

    private static final long JUST_NOW = 200_000_000L;
    private final Map<Integer, Played> levels = new ConcurrentHashMap<>();
    /** Where each speaker or sound is that is playing and has a place: x, y, z and how far it carries. */
    private final Map<Integer, double[]> placed = new ConcurrentHashMap<>();
    /** What the mod plays itself, by its slot. */
    private final Map<Integer, Local> locals = new ConcurrentHashMap<>();

    /** Sound the mod has decoded itself: frames on a slider, heard from everywhere. */
    private static final class Local {
        final String slider;
        final ArrayBlockingQueue<short[]> frames = new ArrayBlockingQueue<>(50);
        volatile long at;
        Out out;

        Local(String slider) {
            this.slider = slider;
        }
    }

    /** A recording of the player's own, for the microphone test. */
    private static final class Own {
        final ArrayDeque<short[]> left;
        final Runnable done;
        final long since = System.nanoTime();
        Out out;

        Own(List<short[]> frames, Runnable done) {
            left = new ArrayDeque<>(frames);
            this.done = done;
        }
    }

    /** One voice on the device, started when something is queued and again after it ran dry. */
    private static final class Out {
        final Speaker.Voice voice;
        private boolean started;

        Out(Speaker.Voice voice) {
            this.voice = voice;
        }

        boolean wants() {
            return DEVICE_BLOCKS - voice.room() < AHEAD;
        }

        void queue(short[] pcm, Speaker speaker) {
            float[] block = new float[pcm.length];
            for (int i = 0; i < block.length; i++) block[i] = pcm[i] / 32768f;
            if (started && voice.dry()) {
                voice.room(); // takes off what was played, or starting would play it again
                started = false;
            }
            voice.queue(block);
            if (!started) voice.start(Speaker.frame(speaker.nanos()));
            started = true;
        }

        boolean dry() {
            return !started || voice.dry();
        }
    }

    private final class Stream {
        final int id;
        final JitterBuffer jitter = new JitterBuffer();
        final OpusDecoder decoder;
        final short[] pcm = new short[VoicePacket.FRAME_SAMPLES];
        final Out out;
        final Muffler muffler = new Muffler();
        long usedAt;
        private boolean fresh = true, known;
        /** The last frame of theirs, for how far it carries, and where that came from. */
        private VoicePacket.Entry from;
        private double x, y, z;
        private final long since = System.nanoTime();

        Stream(int id, Speaker.Voice voice) {
            this.id = id;
            out = new Out(voice);
            try {
                decoder = new OpusDecoder(VoicePacket.SAMPLE_RATE, 1);
            } catch (OpusException e) {
                throw new IllegalStateException(e);
            }
        }

        void add(VoicePacket.Entry e, long now) {
            usedAt = now;
            jitter.add(e.seq(), e.opus(), now);
            if (e.opus().length == 0) return; // an end says nothing of where the frames still waiting come from
            from = e;
            if (e.flat()) {
                out.voice.flat();
                placed.remove(id);
            } else {
                double[] on = e.onEntity() ? game.entity(id) : null;
                x = on == null ? e.x() : on[0];
                y = on == null ? e.y() : on[1];
                z = on == null ? e.z() : on[2];
                out.voice.at(x, y, z, e.range());
                placed.put(id, new double[]{x, y, z, e.range()});
            }
        }

        void fill(long now) {
            float own = game.volume(id);
            if (own == Surroundings.UNKNOWN) {
                if (now - since < HELD_NANOS) return;
                own = 0;
            } else if (!known) {
                known = true;
                if (game.sound(id)) jitter.least(JitterBuffer.SOUND);
            }
            float volume = game.master() * own; // together, so what Master takes off isn't cut off first
            out.voice.gain(Math.min(1, volume)); // the device plays nothing louder than it is
            float walls = from.flat() ? Surroundings.AS_IT_IS : game.walls(id);
            // a room is filled by who is in it; the other side of a wall, less so. With no room nothing goes in, or it would ring in the next one
            out.voice.echo(walls < 0 || game.room().level() == 0 ? 0 : near() / (1 + walls));
            if (walls < 0) muffler.reset();
            while (out.wants()) {
                JitterBuffer.Next next = jitter.next(now);
                if (next.kind() == JitterBuffer.Kind.SILENCE) { // the next talk starts from nothing, as it does where it comes from
                    if (!fresh) decoder.resetState();
                    fresh = true;
                    return;
                }
                fresh = false;
                usedAt = now;
                short[] pcm = decode(next);
                if (game.ownVoice(id, pcm, from.flat() ? null : new VoiceAddon.Place(x, y, z, from.range()))) Arrays.fill(pcm, (short) 0);
                Played played = new Played(Level.peak(pcm), near(), now);
                levels.put(id, played);
                if (played.db() > Level.SILENT && played.near() > 0) game.heard(id);
                if (walls >= 0) muffler.apply(pcm, walls);
                if (volume > 1) MicChain.scale(pcm, volume);
                out.queue(pcm, speaker);
            }
        }

        /** As the device fades it: in a straight line to nothing at its range. */
        private float near() {
            float[] ears = game.ears();
            if (from.flat() || ears == null) return 1;
            double dx = x - ears[0], dy = y - ears[1], dz = z - ears[2];
            return (float) Math.clamp(1 - Math.sqrt(dx * dx + dy * dy + dz * dz) / Math.max(from.range(), 0.01), 0, 1);
        }

        private short[] decode(JitterBuffer.Next next) {
            int n = 0;
            try {
                byte[] opus = next.opus();
                n = opus == null ? decoder.decode(null, 0, 0, pcm, 0, pcm.length, false)
                        : decoder.decode(opus, 0, opus.length, pcm, 0, pcm.length, next.kind() == JitterBuffer.Kind.RECOVER);
            } catch (OpusException | RuntimeException e) {
                // a frame that isn't Opus, whoever made it: silence
            }
            if (n < pcm.length) Arrays.fill(pcm, Math.max(0, n), pcm.length, (short) 0);
            return pcm;
        }
    }

    VoicePlayer(Surroundings game) {
        this.game = game;
        Thread.ofPlatform().daemon().name("SneakyAV voice out").start(this::run);
    }

    /** From here on only voices of {@code session} are played, and the ones playing stop. 0 = none. Any thread. */
    void session(int session) {
        this.session = session;
    }

    /** The peak of what {@code speaker} said just now, in dB before any volume; {@link Level#SILENT} if nothing. Any thread. */
    float level(int speaker) {
        Played p = levels.get(speaker);
        return p == null || System.nanoTime() - p.at() > JUST_NOW ? Level.SILENT : p.db();
    }

    /** How much of that reaches the player from where it was said, 0 to 1. Any thread. */
    float nearness(int speaker) {
        Played p = levels.get(speaker);
        return p == null ? 0 : p.near();
    }

    /** Where the speakers and sounds are that are playing, by their number: x, y, z and how far each carries. Any thread. */
    Map<Integer, double[]> placed() {
        return placed;
    }

    /** Voices from the server. Any thread. */
    void heard(int session, List<VoicePacket.Entry> entries) {
        for (VoicePacket.Entry e : entries) if (!arrived.offer(new Arrived(session, e))) return;
    }

    /** A frame the mod decoded itself, on {@code slider}, always the same one for a slot. They are played one after the other. Any thread. */
    void local(int slot, String slider, short[] frame) {
        Local l = locals.computeIfAbsent(slot, s -> new Local(slider));
        l.at = System.nanoTime();
        l.frames.offer(frame);
    }

    /** As {@link #level(int)}, of what the mod plays itself on {@code slider}. Any thread. */
    float localLevel(String slider) {
        float most = Level.SILENT;
        for (var l : locals.entrySet()) if (l.getValue().slider.equals(slider)) most = Math.max(most, level(localId(l.getKey())));
        return most;
    }

    /** Speakers' numbers are never below 0. */
    private static int localId(int slot) {
        return -1 - slot;
    }

    /** Plays {@code frames} to the player alone, then runs {@code done}. Any thread. */
    void playBack(List<short[]> frames, Runnable done) {
        own = new Own(frames, done);
    }

    /** Stops that. Any thread. */
    void stopPlayBack() {
        own = null;
    }

    @Override
    public void close() {
        closed = true;
    }

    private void run() {
        try {
            while (!closed) {
                try {
                    round(System.nanoTime());
                } catch (RuntimeException e) { // the device went: a new one, a little later
                    LoggerFactory.getLogger("SneakyAV").warn("Voice playback stopped, trying again: {}", e.toString());
                    closeSpeaker();
                    retryAt = System.nanoTime() + RETRY_NANOS;
                }
                Thread.sleep(5);
            }
        } catch (InterruptedException e) {
            // ends below
        } finally {
            closeSpeaker();
        }
    }

    private void round(long now) {
        int session = this.session;
        if (session != playing) {
            playing = session;
            streams.values().forEach(s -> s.out.voice.close());
            streams.clear();
            locals.values().removeIf(l -> {
                if (l.out != null) l.out.voice.close();
                return true;
            });
            levels.clear();
            placed.clear();
        }
        boolean ready = ready(now);
        Arrived a;
        for (int i = 0; i < MOST_ARRIVED && (a = arrived.poll()) != null; i++) {
            if (!ready || a.session() != session) continue;
            VoicePacket.Entry e = a.entry();
            Stream s = streams.get(e.speaker());
            if (s == null) {
                if (e.opus().length == 0 || streams.size() >= MOST_SPEAKERS) continue;
                Speaker.Voice v = speaker.open();
                if (v == null) continue; // the device has no more voices
                streams.put(e.speaker(), s = new Stream(e.speaker(), v));
            }
            s.add(e, now);
        }
        if (!ready) return;
        float[] ears = game.ears();
        if (ears != null) speaker.listener(ears);
        speaker.room(game.room());
        streams.values().removeIf(s -> {
            s.fill(now);
            if (now - s.usedAt < IDLE_NANOS) return false;
            s.out.voice.close();
            levels.remove(s.id);
            placed.remove(s.id);
            return true;
        });
        locals.forEach((slot, l) -> local(slot, l, now));
        own(now);
    }

    private void local(int slot, Local l, long now) {
        if (l.frames.isEmpty() && now - l.at > IDLE_NANOS) {
            if (l.out != null) l.out.voice.close();
            l.out = null;
            locals.remove(slot, l);
            return;
        }
        if (l.out == null) {
            Speaker.Voice v = speaker.open();
            if (v == null) {
                l.frames.clear();
                return;
            }
            l.out = new Out(v);
        }
        float volume = game.master() * game.volume(l.slider);
        l.out.voice.gain(Math.min(1, volume));
        if (l.frames.isEmpty()) return;
        // once started it stays this far behind, so a frame that comes late is still in time
        if (l.out.dry()) for (int i = 0; i < LOCAL_DELAY; i++) l.out.queue(new short[VoicePacket.FRAME_SAMPLES], speaker);
        while (l.out.voice.room() > 0) {
            short[] pcm = l.frames.poll();
            if (pcm == null) return;
            levels.put(localId(slot), new Played(Level.peak(pcm), 1, now));
            if (volume > 1) MicChain.scale(pcm = pcm.clone(), volume);
            l.out.queue(pcm, speaker);
        }
    }

    private void own(long now) {
        Own o = own;
        if (o != playingOwn) { // stopped, or another one
            if (playingOwn != null && playingOwn.out != null) playingOwn.out.voice.close();
            playingOwn = o;
        }
        if (o == null) return;
        if (o.out == null) {
            Speaker.Voice v = speaker.open();
            if (v == null) {
                if (now - o.since > NO_VOICE_NANOS) finish(o);
                return;
            }
            o.out = new Out(v);
        }
        o.out.voice.gain(game.master());
        while (!o.left.isEmpty() && o.out.wants()) o.out.queue(o.left.poll(), speaker);
        if (!o.left.isEmpty() || !o.out.dry()) return;
        o.out.voice.close();
        finish(o);
    }

    private void finish(Own o) {
        playingOwn = null;
        if (own == o) own = null;
        o.done.run();
    }

    /** A speaker on the device the player chose, there only while there is something to play. */
    private boolean ready(long now) {
        boolean needed = !arrived.isEmpty() || own != null || !streams.isEmpty() || !locals.isEmpty();
        if (needed) usedAt = now;
        if (speaker != null && speaker.connected() && device.equals(game.device()) && type == game.audioType()
                && now - usedAt < UNUSED_NANOS) return true;
        if (speaker != null) closeSpeaker();
        if (!needed) return false;
        if (now - retryAt < 0) return false;
        device = game.device();
        type = game.audioType();
        speaker = game.open(device, type);
        return true;
    }

    private void closeSpeaker() {
        streams.clear();
        placed.clear();
        locals.clear();
        Own o = own;
        if (o != null) finish(o);
        playingOwn = null;
        Speaker s = speaker;
        speaker = null;
        if (s != null) s.close();
    }
}
