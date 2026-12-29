package com.sneakyav.client.voice;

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

        /** How loud a speaker is played, by their number: 1 = as they are, more is louder. */
        float volume(int speaker);

        Speaker open(String device, AudioType type);
    }

    /** Blocks kept queued on the device: enough for a slow moment of the game, and at most 60 ms of delay. */
    static final int AHEAD = 3;
    private static final int DEVICE_BLOCKS = 6;
    private static final long IDLE_NANOS = 3_000_000_000L, RETRY_NANOS = 2_000_000_000L;

    private final Surroundings game;
    /** More than a second of a crowd; what a server sends beyond that is dropped. */
    static final int MOST_ARRIVED = 2048, MOST_SPEAKERS = 64;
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
        long usedAt;
        private boolean fresh = true;
        /** The last frame of theirs, for where it came from and how far it carries. */
        private VoicePacket.Entry from;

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
            from = e;
            jitter.add(e.seq(), e.opus(), now);
            if (e.flat()) out.voice.flat();
            else out.voice.at(e.x(), e.y(), e.z(), e.range());
        }

        void fill(long now) {
            float volume = game.master() * game.volume(id); // together, so what Master takes off isn't cut off first
            out.voice.gain(Math.min(1, volume)); // the device plays nothing louder than it is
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
                levels.put(id, new Played(Level.peak(pcm), near(), now));
                if (volume > 1) MicChain.scale(pcm, volume);
                out.queue(pcm, speaker);
            }
        }

        /** As the device fades it: in a straight line to nothing at its range. */
        private float near() {
            float[] ears = game.ears();
            if (from.flat() || ears == null) return 1;
            double dx = from.x() - ears[0], dy = from.y() - ears[1], dz = from.z() - ears[2];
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

    /** Voices from the server. Any thread. */
    void heard(int session, List<VoicePacket.Entry> entries) {
        for (VoicePacket.Entry e : entries) if (!arrived.offer(new Arrived(session, e))) return;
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
            levels.clear();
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
        streams.values().removeIf(s -> {
            s.fill(now);
            if (now - s.usedAt < IDLE_NANOS) return false;
            s.out.voice.close();
            levels.remove(s.id);
            return true;
        });
        own(now);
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
        boolean needed = !arrived.isEmpty() || own != null || !streams.isEmpty();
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
        Own o = own;
        if (o != null) finish(o);
        playingOwn = null;
        Speaker s = speaker;
        speaker = null;
        if (s != null) s.close();
    }
}
