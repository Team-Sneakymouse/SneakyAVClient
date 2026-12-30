package com.sneakyav.protocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Messages on {@value AvProtocol#VIDEO}.
 *
 * <pre>
 * s->c SCREEN(id, kind, origin, right, up, cols, rows, mapIds, picture)   where a screen is; map ids for the texture
 *                                                       swap, and where on those maps the picture goes
 * s->c PLAY(screen, manifest, transport, host, port, path, token, startServerNanos, audio, playback)
 * s->c STOP(screen)                                     stop and forget the screen (map ids show map pixels again)
 * s->c SEGMENT(screen, rendition, index, offset, total, tag, bytes)   PUSH: segment bytes over the game connection
 * s->c FRAME(screen, rendition, pts, bytes)             reserved for live push (one encoded frame as it is made)
 * s->c TOKEN(screen, token)                             a fresh origin token for an HTTP screen, before the old one expires
 * c->s WANT(screen, rendition)                          level of detail; "" = paused (off screen or too far)
 * c->s TRANSPORT_FAILED(screen, transport, reason, playback)   the client can't reach the origin; the server re-plays
 *                                                       by PUSH. {@code playback} is that of the PLAY it failed for: the
 *                                                       server ignores one for a playback the screen no longer has
 * c->s SHOWING(screen, playback, on)                    whether a pushed screen shows its video now: when that changes, and
 *                                                       while it does again every {@link #SHOWING_EVERY_MS}. The server
 *                                                       needn't send them the maps' own pictures meanwhile
 * s->c MARK(epoch)                                      PUSH flow control: count SEGMENT bytes from here, under this epoch
 * c->s ACK(epoch, bytes, tag)                           SEGMENT data bytes received since that MARK, and the tag of the
 *                                                       chunk that ended at that count (the epoch itself for 0 bytes)
 * </pre>
 *
 * <p>PUSH flow control: the server sends MARK once per session (a fresh epoch) before any SEGMENT, and pushes only once
 * the client has acked that epoch, so nothing sent before the MARK (an earlier session's chunks) counts against the new
 * allowance. The client acks its running count of SEGMENT data bytes (every chunk it gets, for any screen, kept or not)
 * about every {@link #ACK_EVERY} bytes, at the end of each segment and within {@link #ACK_WITHIN_MS} ms of any bytes
 * it hasn't acked. Every chunk carries a random tag and an ACK names the tag of the chunk ending at its count, so only a
 * client that has the chunks can ack them; the server keeps at most a few hundred KiB unacked per player. The count and
 * the epoch belong to the connection: they start again only at a new MARK.
 *
 * <p>Media is AV1 in IVF segments. Each segment is one closed GOP of {@code segFrames} frames that starts with a
 * keyframe; frame {@code k} of segment {@code i} is frame {@code i * segFrames + k} of the feed, whatever the IVF
 * timestamps say. Every viewer shows frame {@code floor((serverNow - startServerNanos) * fps)}.
 */
public sealed interface VideoMessage {
    int SCREEN = 0, PLAY = 1, STOP = 2, SEGMENT = 3, FRAME = 4, WANT = 5, TRANSPORT_FAILED = 6, TOKEN = 7, MARK = 8, ACK = 9, SHOWING = 10;

    /** Module id and version in the handshake. */
    String MODULE = "video";
    int VERSION = 3;

    /** Capability bits of the video module. */
    int CAP_AV1 = 1, CAP_MAPS = 2, CAP_QUADS = 4, CAP_HTTP = 8, CAP_PUSH = 16, CAP_ACK = 32;
    /** A client acks at least this often (SEGMENT data bytes), and within this long of any bytes it hasn't acked. */
    int ACK_EVERY = 64 * 1024, ACK_WITHIN_MS = 250;
    /** How often a client says again that a screen shows its video. One not heard of for three times that shows none. */
    int SHOWING_EVERY_MS = 1000;
    /** Limits of the video module, by index: max width, max height, max screens. */
    int LIMIT_MAX_WIDTH = 0, LIMIT_MAX_HEIGHT = 1, LIMIT_MAX_SCREENS = 2;

    /** Screen kinds. MAPS: the picture replaces map textures (vanilla sees the maps). QUAD: a free quad, mod only. */
    int KIND_MAPS = 0, KIND_QUAD = 1;

    /** Transports. HTTP: segments from the server's origin. PUSH: the server sends segments through the game connection. */
    int TRANSPORT_HTTP = 0, TRANSPORT_PUSH = 1;

    String CODEC_AV1 = "AV01";

    /** Largest segment either side accepts (a 2 s GOP of 4K at 30 Mbit/s is under 8 MiB). */
    int MAX_SEGMENT = 8 << 20;
    /** Largest compressed frame (one IVF frame) in a segment; the packager and the feed scan refuse more. */
    int MAX_IVF_FRAME = 4 << 20;
    /** Manifest bounds: frame rate numerator and denominator, frames per segment, segments, renditions. */
    int MAX_FPS_NUM = 240_000, MAX_FPS_DEN = 10_000, MAX_SEG_FRAMES = 600, MAX_SEGMENTS = 1_000_000, MAX_RENDITIONS = 16;
    /** Highest frame rate of any feed (what a client's decode budget is sized for). */
    int MAX_FPS = 60;
    /** Largest chunk of a segment in one SEGMENT message (keeps game packets from queueing behind video). */
    int MAX_CHUNK = 32 * 1024;

    byte[] encode();

    record Rendition(String name, int width, int height, int kbps) { }

    /**
     * What a client needs to fetch and schedule a feed. {@code segments} is how many segments the feed has (0 for
     * live); with {@code loop} the feed repeats, and segment {@code i} is file {@code i % segments}.
     */
    record Manifest(String feed, String codec, int fpsNum, int fpsDen, int segFrames, int segments, boolean loop,
                    boolean live, List<Rendition> renditions) {
        /** Throws IllegalArgumentException outside the bounds; a finite feed needs at least one segment. */
        public Manifest {
            renditions = List.copyOf(renditions);
            if (fpsNum < 1 || fpsNum > MAX_FPS_NUM || fpsDen < 1 || fpsDen > MAX_FPS_DEN || fpsNum > (long) MAX_FPS * fpsDen) {
                throw new IllegalArgumentException("bad frame rate");
            }
            if (segFrames < 1 || segFrames > MAX_SEG_FRAMES) throw new IllegalArgumentException("bad segment length");
            if (segments < (live ? 0 : 1) || segments > MAX_SEGMENTS) throw new IllegalArgumentException("bad segment count");
            if (renditions.isEmpty() || renditions.size() > MAX_RENDITIONS) throw new IllegalArgumentException("bad renditions");
        }

        public double fps() {
            return (double) fpsNum / fpsDen;
        }
    }

    /**
     * {@code pictureX} to {@code pictureHeight}: the part of a map screen's maps the picture goes on, in map pixels (128 a map) from their
     * top left. It is fitted in there in its own shape with black bars, and the maps are see-through around it. A width of 0: it is
     * stretched over all of them.
     */
    record Screen(int id, int kind, double x, double y, double z, float rx, float ry, float rz, float ux, float uy,
                  float uz, int cols, int rows, List<Integer> mapIds, int pictureX, int pictureY, int pictureWidth,
                  int pictureHeight) implements VideoMessage {
        public Screen {
            mapIds = List.copyOf(mapIds);
        }

        /** With the picture on all of its maps. */
        public Screen(int id, int kind, double x, double y, double z, float rx, float ry, float rz, float ux, float uy,
                      float uz, int cols, int rows, List<Integer> mapIds) {
            this(id, kind, x, y, z, rx, ry, rz, ux, uy, uz, cols, rows, mapIds, 0, 0, 0, 0);
        }

        @Override
        public byte[] encode() {
            return AvProtocol.encode(SCREEN, out -> {
                out.writeInt(id);
                out.writeByte(kind);
                out.writeDouble(x); out.writeDouble(y); out.writeDouble(z);
                out.writeFloat(rx); out.writeFloat(ry); out.writeFloat(rz);
                out.writeFloat(ux); out.writeFloat(uy); out.writeFloat(uz);
                out.writeShort(cols);
                out.writeShort(rows);
                AvProtocol.writeInts(out, mapIds);
                out.writeShort(pictureX);
                out.writeShort(pictureY);
                out.writeShort(pictureWidth);
                out.writeShort(pictureHeight);
            });
        }
    }

    /**
     * Start playing a feed on a screen. HTTP: {@code host} empty means the host the player is connected to; a client
     * only accepts another host from its own allowlist. URL = http://host:port + path + "/" + rendition + "/" +
     * fileIndex + ".ivf?t=" + token. {@code audio} is reserved for the audio module's sync cue ("" = none).
     * {@code playback}: the server's number for this PLAY, echoed in TRANSPORT_FAILED.
     */
    record Play(int screen, Manifest manifest, int transport, String host, int port, String path, String token,
                long startServerNanos, String audio, int playback) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(PLAY, out -> {
                out.writeInt(screen);
                writeManifest(out, manifest);
                out.writeByte(transport);
                out.writeUTF(host);
                out.writeShort(port);
                out.writeUTF(path);
                out.writeUTF(token);
                out.writeLong(startServerNanos);
                out.writeUTF(audio);
                out.writeInt(playback);
            });
        }
    }

    record Stop(int screen) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(STOP, out -> out.writeInt(screen));
        }
    }

    /**
     * {@code total} is the segment's size once known, else -1. A chunk with no bytes and a total ends the segment.
     * {@code tag}: random per chunk; the client names the last chunk's tag in its ACK.
     */
    record Segment(int screen, String rendition, long index, int offset, int total, long tag, byte[] data) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(SEGMENT, out -> {
                out.writeInt(screen);
                out.writeUTF(rendition);
                out.writeLong(index);
                out.writeInt(offset);
                out.writeInt(total);
                out.writeLong(tag);
                out.writeInt(data.length);
                out.write(data);
            });
        }
    }

    record Frame(int screen, String rendition, long pts, byte[] data) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(FRAME, out -> {
                out.writeInt(screen);
                out.writeUTF(rendition);
                out.writeLong(pts);
                out.writeInt(data.length);
                out.write(data);
            });
        }
    }

    record Want(int screen, String rendition) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(WANT, out -> {
                out.writeInt(screen);
                out.writeUTF(rendition);
            });
        }
    }

    record TransportFailed(int screen, int transport, String reason, int playback) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(TRANSPORT_FAILED, out -> {
                out.writeInt(screen);
                out.writeByte(transport);
                out.writeUTF(reason);
                out.writeInt(playback);
            });
        }
    }

    /** Replaces the token of an HTTP screen's current PLAY; the client uses it from its next request. */
    record Token(int screen, String token) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(TOKEN, out -> {
                out.writeInt(screen);
                out.writeUTF(token);
            });
        }
    }

    /** Starts PUSH flow control for this session: the client counts SEGMENT data bytes from here and acks {@code epoch}. */
    record Mark(long epoch) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(MARK, out -> out.writeLong(epoch));
        }
    }

    /**
     * SEGMENT data bytes the client has received since the MARK of {@code epoch} (a running count), and the tag of the
     * chunk that ended at {@code bytes} ({@code epoch} itself while {@code bytes} is 0).
     */
    record Ack(long epoch, long bytes, long tag) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(ACK, out -> {
                out.writeLong(epoch);
                out.writeLong(bytes);
                out.writeLong(tag);
            });
        }
    }

    /** Whether {@code screen} shows the video of {@code playback} now. */
    record Showing(int screen, int playback, boolean on) implements VideoMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(SHOWING, out -> {
                out.writeInt(screen);
                out.writeInt(playback);
                out.writeBoolean(on);
            });
        }
    }

    /** Decodes one message; {@code null} for a type this version doesn't know. Throws on malformed input. */
    static VideoMessage decode(byte[] data) throws IOException {
        DataInputStream in = AvProtocol.in(data);
        int type = in.readUnsignedByte();
        VideoMessage m = switch (type) {
            case SCREEN -> new Screen(in.readInt(), in.readUnsignedByte(), in.readDouble(), in.readDouble(), in.readDouble(),
                    in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat(),
                    in.readUnsignedShort(), in.readUnsignedShort(), AvProtocol.readInts(in, AvProtocol.MAX_LIST),
                    in.readUnsignedShort(), in.readUnsignedShort(), in.readUnsignedShort(), in.readUnsignedShort());
            case PLAY -> new Play(in.readInt(), readManifest(in), in.readUnsignedByte(), AvProtocol.readUTF(in), in.readUnsignedShort(),
                    AvProtocol.readUTF(in), AvProtocol.readUTF(in), in.readLong(), AvProtocol.readUTF(in), in.readInt());
            case STOP -> new Stop(in.readInt());
            case SEGMENT -> new Segment(in.readInt(), AvProtocol.readUTF(in), in.readLong(), in.readInt(), in.readInt(),
                    in.readLong(), AvProtocol.readBytes(in, MAX_CHUNK));
            case FRAME -> new Frame(in.readInt(), AvProtocol.readUTF(in), in.readLong(), AvProtocol.readBytes(in, AvProtocol.MAX_SERVER_PAYLOAD));
            case WANT -> new Want(in.readInt(), AvProtocol.readUTF(in));
            case TRANSPORT_FAILED -> new TransportFailed(in.readInt(), in.readUnsignedByte(), AvProtocol.readUTF(in), in.readInt());
            case TOKEN -> new Token(in.readInt(), AvProtocol.readUTF(in));
            case MARK -> new Mark(in.readLong());
            case ACK -> new Ack(in.readLong(), in.readLong(), in.readLong());
            case SHOWING -> new Showing(in.readInt(), in.readInt(), in.readBoolean());
            default -> null;
        };
        if (m != null) AvProtocol.end(in);
        return m;
    }

    private static void writeManifest(DataOutputStream out, Manifest m) throws IOException {
        out.writeUTF(m.feed());
        out.writeUTF(m.codec());
        out.writeInt(m.fpsNum());
        out.writeInt(m.fpsDen());
        out.writeShort(m.segFrames());
        out.writeInt(m.segments());
        out.writeBoolean(m.loop());
        out.writeBoolean(m.live());
        out.writeShort(m.renditions().size());
        for (Rendition r : m.renditions()) {
            out.writeUTF(r.name());
            out.writeShort(r.width());
            out.writeShort(r.height());
            out.writeInt(r.kbps());
        }
    }

    private static Manifest readManifest(DataInputStream in) throws IOException {
        String feed = AvProtocol.readUTF(in), codec = AvProtocol.readUTF(in);
        int num = in.readInt(), den = in.readInt(), segFrames = in.readUnsignedShort(), segments = in.readInt();
        boolean loop = in.readBoolean(), live = in.readBoolean();
        int n = AvProtocol.count(in, MAX_RENDITIONS, 10);
        List<Rendition> rs = new ArrayList<>(n);
        for (int i = 0; i < n; i++) rs.add(new Rendition(AvProtocol.readUTF(in), in.readUnsignedShort(), in.readUnsignedShort(), in.readInt()));
        try {
            return new Manifest(feed, codec, num, den, segFrames, segments, loop, live, rs);
        } catch (IllegalArgumentException e) {
            throw new IOException("bad manifest: " + e.getMessage());
        }
    }
}
