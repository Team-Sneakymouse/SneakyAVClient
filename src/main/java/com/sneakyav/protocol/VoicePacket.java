package com.sneakyav.protocol;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * One voice packet: {@code [type u8][session i32][counter i64]} in the clear, then the sealed body ({@link VoiceCrypto}).
 * A relay in front of the server only needs the session to pass it on.
 *
 * <pre>
 * c->s HELLO(token i64)             every so often, with the last HELLO_ACK's token; 0 = the server's answers don't arrive
 * s->c HELLO_ACK(token i64)         to where a packet came from. The server sends voice to an address only once its token
 *                                   came back from there, so nobody can have voice sent to someone else
 * c->s MIC(seq i32, mode u8, opus)  20 ms of voice; no opus = the talk ended
 * s->c BUNDLE(entries)              everyone and everything this player hears, in one packet (or a few)
 *                                   speaker: a player (SPEAKER) or a sound of the server's (SOUND)
 *   entry: [speaker u16][flags u8][seq i32] ([range u16, 1/16 block][x y z f32] unless FLAT) [length u16][opus]
 * </pre>
 */
public final class VoicePacket {
    private VoicePacket() { }

    public static final byte HELLO = 1, MIC = 2, HELLO_ACK = 3, BUNDLE = 4;

    public static final int HEADER_BYTES = 13, TAG_BYTES = 16;
    /** Largest packet: it fits every ordinary connection without being split. */
    public static final int MAX_BYTES = 1200;
    /** Largest Opus frame a client may send (200 kbit/s at 20 ms). */
    public static final int MAX_OPUS = 500;
    public static final int MAX_BODY = MAX_BYTES - HEADER_BYTES - TAG_BYTES;
    /** Largest Opus frame in a BUNDLE: music may take more than a voice. */
    public static final int MAX_SOUND = 1100;
    public static final float MAX_RANGE = 4095;

    /** 20 ms at 48 kHz. */
    public static final int SAMPLE_RATE = 48_000, FRAME_SAMPLES = 960;

    /** Ways to talk: MIC's mode, and the low bits of an entry's flags. */
    public static final int NORMAL = 0, WHISPER = 1, SHOUT = 2;
    private static final int MODE_BITS = 3;
    /** Entry flag: heard at any distance and from nowhere in particular (a channel). */
    public static final int FLAT = 4;
    /** Entry flag: the sound comes from its entity (SOUND) if the player has it loaded, else from the place given. */
    public static final int ON_ENTITY = 8;

    /** The body of HELLO and HELLO_ACK. */
    public static byte[] token(long token) {
        return ByteBuffer.allocate(8).putLong(token).array();
    }

    public static long readToken(byte[] body) throws IOException {
        if (body.length != 8) throw new IOException("token of " + body.length);
        return ByteBuffer.wrap(body).getLong();
    }

    public record Mic(int seq, int mode, byte[] opus) {
        public byte[] encode() {
            return ByteBuffer.allocate(5 + opus.length).putInt(seq).put((byte) mode).put(opus).array();
        }

        public static Mic decode(byte[] body) throws IOException {
            if (body.length < 5 || body.length > 5 + MAX_OPUS) throw new IOException("mic body of " + body.length);
            ByteBuffer in = ByteBuffer.wrap(body);
            int seq = in.getInt(), mode = in.get();
            if (mode < NORMAL || mode > SHOUT) throw new IOException("mode " + mode);
            return new Mic(seq, mode, Arrays.copyOfRange(body, 5, body.length));
        }
    }

    /** @param range how far it carries, in blocks; 0 for a flat one, which has no place either */
    public record Entry(int speaker, int mode, boolean flat, boolean onEntity, int seq, float range, float x, float y, float z, byte[] opus) {
        public static Entry flat(int speaker, int mode, int seq, byte[] opus) {
            return new Entry(speaker, mode, true, false, seq, 0, 0, 0, 0, opus);
        }

        public int bytes() {
            return 9 + (flat ? 0 : 14) + opus.length;
        }

        public void write(ByteBuffer out) {
            out.putShort((short) speaker).put((byte) (mode | (flat ? FLAT : 0) | (onEntity ? ON_ENTITY : 0))).putInt(seq);
            if (!flat) out.putShort((short) Math.round(Math.clamp(range, 0, MAX_RANGE) * 16)).putFloat(x).putFloat(y).putFloat(z);
            out.putShort((short) opus.length).put(opus);
        }
    }

    public static List<Entry> readBundle(byte[] body) throws IOException {
        ByteBuffer in = ByteBuffer.wrap(body);
        List<Entry> entries = new ArrayList<>();
        try {
            while (in.hasRemaining()) {
                int speaker = in.getShort() & 0xFFFF, flags = in.get(), seq = in.getInt();
                boolean flat = (flags & FLAT) != 0;
                float range = 0, x = 0, y = 0, z = 0;
                if (!flat) {
                    range = (in.getShort() & 0xFFFF) / 16f;
                    x = in.getFloat();
                    y = in.getFloat();
                    z = in.getFloat();
                    if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) throw new IOException("no such place");
                }
                int length = in.getShort() & 0xFFFF;
                if (length > MAX_SOUND || length > in.remaining()) throw new IOException("frame of " + length);
                byte[] opus = new byte[length];
                in.get(opus);
                entries.add(new Entry(speaker, flags & MODE_BITS, flat, (flags & ON_ENTITY) != 0, seq, range, x, y, z, opus));
            }
        } catch (BufferUnderflowException e) {
            throw new IOException("bundle cut short");
        }
        return entries;
    }

    /** The session in a packet's header, or 0 (never a session) if it is too short to be a packet. */
    public static int session(byte[] packet, int length) {
        return length < HEADER_BYTES + TAG_BYTES ? 0 : ByteBuffer.wrap(packet).getInt(1);
    }
}
