package com.sneakyav.client.voice;

import com.sneakyav.client.audio.AudioType;
import com.sneakyav.client.audio.Speaker;
import com.sneakyav.protocol.VoicePacket;
import org.concentus.OpusDecoder;
import org.concentus.OpusException;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Plays everyone's voices, each from where they stand, on a thread and sound context of its own. */
final class VoicePlayer implements AutoCloseable {
    /** What it asks the game, from its own thread. */
    interface Surroundings {
        /** Where the player hears from: position, forward and up, three each; null outside a world. */
        float[] ears();

        /** The sound device's name, empty = the system's default. */
        String device();

        AudioType audioType();

        /** How loud a speaker is played, 0 to 2, by their number. */
        float volume(int speaker);

        Speaker open(String device, AudioType type);
    }

    /** Blocks kept queued on the device: enough for a slow moment of the game, and at most 60 ms of delay. */
    static final int AHEAD = 3;
    private static final int DEVICE_BLOCKS = 6;
    private static final long IDLE_NANOS = 3_000_000_000L, RETRY_NANOS = 2_000_000_000L;

    private final Surroundings game;
    private final ConcurrentLinkedQueue<VoicePacket.Entry> arrived = new ConcurrentLinkedQueue<>();
    private final Map<Integer, Stream> streams = new HashMap<>();
    private volatile Own own;
    private volatile boolean closed;
    private Speaker speaker;
    private String device;
    private AudioType type;
    private long retryAt;

    /** A recording of the player's own, for the microphone test. */
    private static final class Own {
        final ArrayDeque<short[]> left;
        final Runnable done;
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
        Out out;
        long usedAt;

        Stream(int id) {
            this.id = id;
            try {
                decoder = new OpusDecoder(VoicePacket.SAMPLE_RATE, 1);
            } catch (OpusException e) {
                throw new IllegalStateException(e);
            }
        }

        void add(VoicePacket.Entry e, long now) {
            usedAt = now;
            jitter.add(e.seq(), e.opus(), now);
            if (out == null) return;
            if (e.flat()) out.voice.flat();
            else out.voice.at(e.x(), e.y(), e.z(), e.range());
        }

        void fill(long now) {
            out.voice.gain(game.volume(id));
            while (out.wants()) {
                JitterBuffer.Next next = jitter.next(now);
                if (next.kind() == JitterBuffer.Kind.SILENCE) return;
                usedAt = now;
                out.queue(decode(next), speaker);
            }
        }

        private short[] decode(JitterBuffer.Next next) {
            try {
                byte[] opus = next.opus();
                if (opus == null) decoder.decode(null, 0, 0, pcm, 0, pcm.length, false);
                else decoder.decode(opus, 0, opus.length, pcm, 0, pcm.length, next.kind() == JitterBuffer.Kind.RECOVER);
            } catch (OpusException | RuntimeException e) { // a frame that isn't Opus, whoever made it: silence
                java.util.Arrays.fill(pcm, (short) 0);
            }
            return pcm;
        }
    }

    VoicePlayer(Surroundings game) {
        this.game = game;
        Thread.ofPlatform().daemon().name("SneakyAV voice out").start(this::run);
    }

    /** Voices from the server. Any thread. */
    void heard(List<VoicePacket.Entry> entries) {
        arrived.addAll(entries);
    }

    /** Plays {@code frames} to the player alone, then runs {@code done}. Any thread. */
    void playBack(List<short[]> frames, Runnable done) {
        own = new Own(frames, done);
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
        boolean ready = ready(now);
        for (VoicePacket.Entry e; (e = arrived.poll()) != null; ) {
            if (!ready) continue;
            Stream s = streams.get(e.speaker());
            if (s == null) {
                if (e.opus().length == 0) continue;
                streams.put(e.speaker(), s = new Stream(e.speaker()));
            }
            if (s.out == null) {
                Speaker.Voice v = speaker.open();
                if (v != null) s.out = new Out(v);
            }
            s.add(e, now);
        }
        if (!ready) return;
        float[] ears = game.ears();
        if (ears != null) speaker.listener(ears);
        streams.values().removeIf(s -> {
            if (s.out == null) return true;
            s.fill(now);
            if (now - s.usedAt < IDLE_NANOS) return false;
            s.out.voice.close();
            return true;
        });
        own(now);
    }

    private void own(long now) {
        Own o = own;
        if (o == null) return;
        if (o.out == null) {
            Speaker.Voice v = speaker.open();
            if (v == null) return;
            o.out = new Out(v);
        }
        while (!o.left.isEmpty() && o.out.wants()) o.out.queue(o.left.poll(), speaker);
        if (!o.left.isEmpty() || !o.out.dry()) return;
        o.out.voice.close();
        if (own == o) own = null;
        o.done.run();
    }

    /** A speaker on the device the player chose, there only while there is something to play. */
    private boolean ready(long now) {
        if (speaker != null && speaker.connected() && device.equals(game.device()) && type == game.audioType()) return true;
        if (speaker != null) closeSpeaker();
        if (arrived.isEmpty() && own == null) return false;
        if (now - retryAt < 0) return false;
        device = game.device();
        type = game.audioType();
        speaker = game.open(device, type);
        return true;
    }

    private void closeSpeaker() {
        streams.clear();
        Own o = own;
        own = null;
        if (o != null) o.done.run();
        Speaker s = speaker;
        speaker = null;
        if (s != null) s.close();
    }
}
