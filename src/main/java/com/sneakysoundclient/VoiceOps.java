package com.sneakysoundclient;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;

/** The operations in a VOICES message, and the answers to them. See docs/companion-protocol.md, "Voices". */
final class VoiceOps {

    static final int MAX_OPS = 512;
    /** The longest clip: the longest track at half its pitch, and the silence that fills its last frame. */
    static final int MAX_LENGTH = AudioDecoder.MAX_SECONDS * AudioDecoder.RATE * 2 + 960;
    /** Half to double speed, and a little, as a server lets a pitch give way for a clip to fill its last frame. */
    static final int MIN_RATE = 23_000, MAX_RATE = 100_000;
    static final float MAX_GAIN = 64f;

    static final int READY = 0, PLAYING = 1, FAILED = 2;
    /** Why a voice FAILED. */
    static final int OTHER = 0, NO_FILE = 1, LATE = 2, UNPLAYABLE = 3, FULL = 4, NO_ENGINE = 5;

    private VoiceOps() {
    }

    sealed interface Op {
    }

    record Play(int voice, String hash, long anchorNanos, int anchorSample, int length, int loopFrom, int rate, float gain,
                String slider, float level, Place place) implements Op {

        /** Whether its numbers make sense; if not, it can't be played. */
        boolean valid() {
            return length > 0 && length <= MAX_LENGTH && loopFrom >= -1 && loopFrom < length
                    && rate >= MIN_RATE && rate <= MAX_RATE
                    && gain >= 0 && gain <= MAX_GAIN && level >= 0 && level <= 1 && place.valid();
        }

        /** Where in the clip the timeline is at {@code index}, or -1 past its end. */
        int position(long index) {
            if (index < length) return (int) Math.max(0, index);
            return loopFrom < 0 ? -1 : (int) (loopFrom + (index - loopFrom) % (length - loopFrom));
        }
    }

    record Start(int voice, long atNanos, int fadeMillis) implements Op {
    }

    record Stop(int voice, long atNanos, int fadeMillis) implements Op {
    }

    record Level(int voice, float level, int rampMillis) implements Op {
    }

    record Move(int voice, Place place) implements Op {
    }

    record Reset() implements Op {
    }

    /** Flat (no direction), at a point, or on an entity by its network id. */
    record Place(Kind kind, double x, double y, double z, int entity, float range) {
        enum Kind { FLAT, POINT, ENTITY }

        static final Place FLAT = new Place(Kind.FLAT, 0, 0, 0, 0, 0f);

        boolean valid() {
            return kind == Kind.FLAT || range > 0 && range < Float.POSITIVE_INFINITY;
        }
    }

    /** What follows the type byte. Stops at an operation it doesn't know; a broken message throws. */
    static List<Op> read(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        if (count > MAX_OPS) throw new IOException(count + " voice operations");
        List<Op> ops = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            switch (in.readUnsignedByte()) {
                case 0 -> ops.add(new Play(in.readInt(), HexFormat.of().formatHex(hash(in)), in.readLong(), in.readInt(), in.readInt(),
                        in.readInt(), in.readInt(), in.readFloat(), in.readUTF(), in.readFloat(), place(in)));
                case 1 -> ops.add(new Start(in.readInt(), in.readLong(), in.readInt()));
                case 2 -> ops.add(new Stop(in.readInt(), in.readLong(), in.readInt()));
                case 3 -> ops.add(new Level(in.readInt(), in.readFloat(), in.readInt()));
                case 4 -> ops.add(new Move(in.readInt(), place(in)));
                case 5 -> ops.add(new Reset());
                default -> {
                    return ops;
                }
            }
        }
        return ops;
    }

    private static byte[] hash(DataInputStream in) throws IOException {
        byte[] hash = new byte[32];
        in.readFully(hash);
        return hash;
    }

    private static Place place(DataInputStream in) throws IOException {
        return switch (in.readUnsignedByte()) {
            case 0 -> Place.FLAT;
            case 1 -> new Place(Place.Kind.POINT, in.readInt() / 32.0, in.readInt() / 32.0, in.readInt() / 32.0, 0, in.readFloat());
            case 2 -> new Place(Place.Kind.ENTITY, 0, 0, 0, in.readInt(), in.readFloat());
            default -> throw new IOException("unknown voice place");
        };
    }

    static byte[] ready(int voice) {
        return state(voice, READY);
    }

    static byte[] playing(int voice) {
        return state(voice, PLAYING);
    }

    private static byte[] state(int voice, int state) {
        return SneakySoundClient.bytes(SneakySoundClient.VOICE_STATE, out -> {
            out.writeInt(voice);
            out.writeByte(state);
        });
    }

    static byte[] failed(int voice, int code, String reason) {
        return SneakySoundClient.bytes(SneakySoundClient.VOICE_STATE, out -> {
            out.writeInt(voice);
            out.writeByte(FAILED);
            out.writeByte(code);
            out.writeUTF(shortened(reason));
        });
    }

    /** {@code pingMillis}: the round trip, or -1. {@code voices}: the numbers of those it has, at most {@link VoiceEngine#MAX_VOICES}. */
    static byte[] engine(boolean ready, String reason, int pingMillis, Collection<Integer> voices) {
        return SneakySoundClient.bytes(SneakySoundClient.ENGINE, out -> {
            out.writeBoolean(ready);
            out.writeUTF(shortened(reason));
            out.writeInt(pingMillis);
            out.writeByte(voices.size());
            for (int voice : voices) out.writeInt(voice);
        });
    }

    /** The server refuses a reason over 200 characters. */
    private static String shortened(String reason) {
        return reason.length() <= 200 ? reason : reason.substring(0, 200);
    }
}
