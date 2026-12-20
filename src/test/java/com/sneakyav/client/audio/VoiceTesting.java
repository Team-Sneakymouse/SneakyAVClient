package com.sneakyav.client.audio;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** What the voice tests share. */
final class VoiceTesting {

    static final String HASH = "ab".repeat(32);

    private VoiceTesting() {
    }

    /** A 48 kHz mono WAV whose sample {@code i} is {@link #sample}: no two nearby places in it are alike. */
    static Path ramp(Path dir, int samples) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + samples * 2).put("WAVEfmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(48_000).putInt(96_000).putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(samples * 2);
        for (int i = 0; i < samples; i++) b.putShort(sample(i));
        Path file = dir.resolve("ramp-" + samples + ".wav");
        Files.write(file, b.array());
        return file;
    }

    /** Goes up by one each sample, from 1 to 20011 and round again. */
    static short sample(long i) {
        return (short) (1 + i % 20_011);
    }

    static VoiceOps.Play play(int voice, int length, int loopFrom) {
        return new VoiceOps.Play(voice, HASH, 0, 0, length, loopFrom, 48_000, 1f, "music", 1f, VoiceOps.Place.FLAT);
    }

    static ClipStream.Source source(Path file) {
        return new ClipStream.Source() {
            @Override
            public Path open() {
                return file;
            }

            @Override
            public void close() {
            }
        };
    }

    static void until(String what, BooleanSupplier done) throws InterruptedException {
        long end = System.nanoTime() + 10_000_000_000L;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("not in time: " + what);
            Thread.sleep(1);
        }
    }

    /** Answers as "READY 7", "PLAYING 7", "FAILED 7 2" or "ENGINE true". */
    static String text(byte[] message) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(message))) {
            if (in.readUnsignedByte() == AudioModule.ENGINE) return "ENGINE " + in.readBoolean();
            int voice = in.readInt();
            return switch (in.readUnsignedByte()) {
                case VoiceOps.READY -> "READY " + voice;
                case VoiceOps.PLAYING -> "PLAYING " + voice;
                default -> "FAILED " + voice + " " + in.readUnsignedByte();
            };
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The numbers in an ENGINE. */
    static List<Integer> voices(byte[] engine) {
        ByteBuffer in = ByteBuffer.wrap(engine);
        in.position(2);
        in.position(4 + in.getShort());
        in.getInt();
        List<Integer> voices = new ArrayList<>();
        for (int n = in.get(); n > 0; n--) voices.add(in.getInt());
        if (in.hasRemaining()) throw new IllegalStateException(in.remaining() + " bytes left over");
        return voices;
    }

    /** An engine's surroundings on a clock the test moves; the server's clock is {@link #OFFSET} ahead of it. */
    static final class Around implements VoiceEngine.Surroundings {
        static final long OFFSET = 5_000_000_000_000L;
        Path file;
        volatile long nanos = 1_000_000_000L;
        boolean synced = true;
        float volume = 1f;
        int ping = 50;
        int listening = -1;
        final List<String> sent = new ArrayList<>();
        /** The voices each ENGINE named. */
        final List<List<Integer>> lists = new ArrayList<>();
        /** Whether {@link #sent} has an ENGINE that says what the last one did, too. */
        boolean repeats;
        private String engine;
        /** When the game ran a tick, if it stands still. */
        Long ticked;
        /** The player's choice of device; null for no voice chat. */
        volatile String device = "";
        volatile AudioType type = AudioType.NORMAL;
        java.util.function.Supplier<Speaker> opener;
        /** The meters: whether they are looked at, what they were told, and whether telling them fails. */
        boolean metering, meterFails;
        final List<String> heard = new ArrayList<>();

        @Override
        public boolean metering(String slider) {
            return metering;
        }

        @Override
        public void heard(String slider, float peak, long atNanos) {
            if (meterFails) throw new IllegalStateException("no meter");
            heard.add(slider);
        }

        @Override
        public String device() {
            return device;
        }

        @Override
        public AudioType audioType() {
            return type;
        }

        @Override
        public Speaker open(String device, AudioType type) {
            return opener.get();
        }

        @Override
        public Long serverOffset() {
            return synced ? OFFSET : null;
        }

        @Override
        public int ping() {
            return ping;
        }

        @Override
        public int listening() {
            return listening;
        }

        @Override
        public float volume(String slider) {
            return volume;
        }

        @Override
        public float[] listener() {
            return new float[] {0, 0, 0, 0, 0, -1, 0, 1, 0};
        }

        @Override
        public ClipStream.Source file(String hash) {
            return source(file);
        }

        @Override
        public synchronized void send(Object connection, byte[] message) {
            String text = text(message);
            if (message[0] == AudioModule.ENGINE) {
                boolean again = text.equals(engine);
                engine = text;
                lists.add(voices(message));
                if (again && !repeats) return;
            }
            sent.add(text);
        }

        @Override
        public long nanoTime() {
            return nanos;
        }

        @Override
        public long ticked() {
            return ticked == null ? nanos : ticked;
        }

        long server() {
            return nanos + OFFSET;
        }
    }
}
