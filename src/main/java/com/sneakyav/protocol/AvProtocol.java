package com.sneakyav.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Wire format between the SneakyAV plugin and the SneakyAVClient mod.
 *
 * <p>This package is kept byte-for-byte identical in both repositories. Both run the same test vectors
 * ({@code src/test/resources/protocol-vectors.txt}); change the two copies and the vectors together.
 *
 * <p>One namespace, one channel per module. Each plugin message is one message: a type byte, then its fields
 * (big-endian, strings as {@link DataOutputStream#writeUTF}). Unknown types decode to {@code null} and are ignored by
 * both sides, so a newer peer can add messages without breaking an older one.
 *
 * <ul>
 *   <li>{@value #CORE}: handshake (HELLO / WELCOME with one capability entry per module), clock sync, status.</li>
 *   <li>{@value #VIDEO}: screens, playback, media pushed through the game connection.</li>
 *   <li>{@value #VOICE}: voice chat's setup, and its packets when UDP doesn't get through.</li>
 *   <li>{@value #MODELS}: ModelEngine's creatures, which the mod downloads once and draws itself.</li>
 *   <li>later {@code sneakyav:audio}: cached-file playback. It joins the handshake as one more module.</li>
 * </ul>
 */
public final class AvProtocol {
    private AvProtocol() { }

    public static final String NAMESPACE = "sneakyav";
    public static final String CORE = NAMESPACE + ":core";
    public static final String VIDEO = NAMESPACE + ":video";
    public static final String VOICE = NAMESPACE + ":voice";
    public static final String MODELS = NAMESPACE + ":models";

    /** Version of the core channel. A module carries its own version in the handshake. */
    public static final int VERSION = 1;

    /** Largest payload a client may send (vanilla serverbound custom payload limit). */
    public static final int MAX_CLIENT_PAYLOAD = 32767;
    /** Largest payload the server sends (vanilla clientbound custom payload limit is 1 MiB). */
    public static final int MAX_SERVER_PAYLOAD = 1 << 20;

    static final int MAX_LIST = 1024;

    /** Writes one message: its type byte, then the fields {@code body} writes. */
    static byte[] encode(int type, Body body) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(type);
            body.write(out);
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    interface Body {
        void write(DataOutputStream out) throws IOException;
    }

    static DataInputStream in(byte[] data) {
        return new DataInputStream(new ByteArrayInputStream(data));
    }

    /**
     * A list length read from the wire, refused above {@code max} or when the bytes left can't hold that many items of
     * at least {@code minItemBytes} each (checked before anything is allocated for them).
     */
    static int count(DataInputStream in, int max, int minItemBytes) throws IOException {
        int n = in.readUnsignedShort();
        if (n > max) throw new IOException("list of " + n + " over " + max);
        if ((long) n * minItemBytes > in.available()) throw new IOException("list of " + n + " longer than the message");
        return n;
    }

    /** A string as {@link DataOutputStream#writeUTF} wrote it; its length is checked against the bytes left first. */
    static String readUTF(DataInputStream in) throws IOException {
        in.mark(2);
        int n = in.readUnsignedShort();
        if (n > in.available()) throw new IOException("string of " + n + " bytes longer than the message");
        in.reset();
        return in.readUTF();
    }

    static void writeInts(DataOutputStream out, List<Integer> values) throws IOException {
        out.writeShort(values.size());
        for (int v : values) out.writeInt(v);
    }

    static List<Integer> readInts(DataInputStream in, int max) throws IOException {
        int n = count(in, max, 4);
        List<Integer> values = new ArrayList<>(n);
        for (int i = 0; i < n; i++) values.add(in.readInt());
        return List.copyOf(values);
    }

    static byte[] readBytes(DataInputStream in, int max) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > max) throw new IOException("byte block of " + n + " over " + max);
        if (n > in.available()) throw new IOException("byte block of " + n + " longer than the message");
        byte[] bytes = new byte[n];
        in.readFully(bytes); // exactly n, or EOFException: a short block must not pass as a whole one
        return bytes;
    }

    /** True when nothing is left after a message: trailing bytes mean the peer and we disagree on the format. */
    static void end(DataInputStream in) throws IOException {
        if (in.read() != -1) throw new IOException("trailing bytes");
    }
}
