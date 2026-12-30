package com.sneakyav.protocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Messages on {@value AvProtocol#MODELS}: creatures the mod draws and moves itself. A creature's parts stay on the server
 * as ever; the mod is told what the creature does and not where each part is.
 *
 * <pre>
 * s->c SOURCE(url)                where files are downloaded, each at url + its hash; "" = only through the game connection
 * s->c OFFER(hash)                a creature near the player has this model ({@link ModelFile})
 * c->s WANT(hash)                 send this file, a model or one of its pictures, through the game connection
 * s->c FILE(hash, bytes)          the file; no bytes = there is none, or it is too large for a message
 * c->s HAVE(hash)                 the model and all its pictures are ready: creatures with it may be shown
 * c->s GONE(hash)                 not any more: it took memory and wasn't used
 * s->c SHOW(id, hash, turn, look, playing)  draw this creature
 * s->c STATE(id, playing)         it does something the mod can't know by itself
 * s->c TURN(id, turn)             it looks another way
 * s->c LOOK(id, look)             its parts look different, or it is drawn from another place
 * s->c HIDE(id)                   its real parts are back, or it is gone
 * c->s CANT(id)                   the mod can't draw this one: the server has to go on with its parts
 * c->s ACTIVE(on)                 the player's own switch; on when the module is
 * </pre>
 */
public sealed interface ModelMessage {
    String MODULE = "models";
    int VERSION = 1;

    int SOURCE = 0, OFFER = 1, WANT = 2, FILE = 3, HAVE = 4, GONE = 5, SHOW = 6, STATE = 7, TURN = 8, LOOK = 9, HIDE = 10, CANT = 11, ACTIVE = 12;

    int HASH_BYTES = 32;
    /** What fits into a FILE: its type, hash and length come first. */
    int MAX_FILE = AvProtocol.MAX_SERVER_PAYLOAD - 1 - HASH_BYTES - 4;
    int MAX_PLAYING = 64;
    int MAX_URL = 256;

    byte[] encode();

    record Source(String url) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(SOURCE, out -> out.writeUTF(url));
        }
    }

    record Offer(String hash) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(OFFER, out -> writeHash(out, hash));
        }
    }

    record Want(String hash) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(WANT, out -> writeHash(out, hash));
        }
    }

    record File(String hash, byte[] bytes) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(FILE, out -> {
                writeHash(out, hash);
                out.writeInt(bytes.length);
                out.write(bytes);
            });
        }
    }

    record Have(String hash) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(HAVE, out -> writeHash(out, hash));
        }
    }

    record Gone(String hash) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(GONE, out -> writeHash(out, hash));
        }
    }

    /** Which way it looks: its body, and its head to the right of that and down. A full turn is 256. */
    record Angles(byte body, byte side, byte down) {
        void write(DataOutputStream out) throws IOException {
            out.writeByte(body);
            out.writeByte(side);
            out.writeByte(down);
        }

        static Angles read(DataInputStream in) throws IOException {
            return new Angles(in.readByte(), in.readByte(), in.readByte());
        }

        /** In radians: body, side, down. */
        public float[] radians() {
            return new float[]{radians(body), radians(side), radians(down)};
        }

        private static float radians(byte angle) {
            return (float) (angle * Math.PI / 128);
        }

        /** {@code degrees} as one of these. */
        public static byte of(float degrees) {
            return (byte) Math.round(degrees * 256 / 360);
        }
    }

    /** One bone looks like bone {@code like} of {@code model} (null: its own), or like nothing if -1. */
    record Change(int bone, int tint, int like, String model) { }

    /**
     * Where it is drawn and how it differs from its file. {@code anchor}: the network id of one of its parts, which the
     * player's game has as an empty display that rides whatever the parts ride. {@code x, y, z}: its feet from there.
     */
    record Appearance(int anchor, float x, float y, float z, float scale, int tint, List<Change> changes) {
        public Appearance {
            changes = List.copyOf(changes);
        }

        void write(DataOutputStream out) throws IOException {
            out.writeInt(anchor);
            out.writeFloat(x);
            out.writeFloat(y);
            out.writeFloat(z);
            out.writeFloat(scale);
            out.writeInt(tint);
            out.writeShort(changes.size());
            for (Change c : changes) {
                out.writeShort(c.bone);
                out.writeInt(c.tint);
                out.writeShort(c.like);
                out.writeBoolean(c.model != null);
                if (c.model != null) writeHash(out, c.model);
            }
        }

        static Appearance read(DataInputStream in) throws IOException {
            int anchor = in.readInt();
            float x = finite(in), y = finite(in), z = finite(in), scale = finite(in);
            int tint = in.readInt();
            int n = AvProtocol.count(in, AvProtocol.MAX_LIST, 9);
            List<Change> changes = new ArrayList<>(n);
            for (int i = 0; i < n; i++) changes.add(new Change(in.readUnsignedShort(), in.readInt(), in.readShort(), in.readBoolean() ? readHash(in) : null));
            return new Appearance(anchor, x, y, z, scale, tint, changes);
        }
    }

    record Show(int id, String hash, Angles angles, Appearance look, List<Playing> playing) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(SHOW, out -> {
                out.writeInt(id);
                writeHash(out, hash);
                angles.write(out);
                look.write(out);
                writePlaying(out, playing);
            });
        }
    }

    record State(int id, List<Playing> playing) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(STATE, out -> {
                out.writeInt(id);
                writePlaying(out, playing);
            });
        }
    }

    record Turn(int id, Angles angles) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(TURN, out -> {
                out.writeInt(id);
                angles.write(out);
            });
        }
    }

    record Look(int id, Appearance look) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(LOOK, out -> {
                out.writeInt(id);
                look.write(out);
            });
        }
    }

    record Hide(int id) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(HIDE, out -> out.writeInt(id));
        }
    }

    record Cant(int id) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(CANT, out -> out.writeInt(id));
        }
    }

    record Active(boolean on) implements ModelMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(ACTIVE, out -> out.writeBoolean(on));
        }
    }

    /** Decodes one message; {@code null} for a type this version doesn't know. Throws on malformed input. */
    static ModelMessage decode(byte[] data) throws IOException {
        DataInputStream in = AvProtocol.in(data);
        ModelMessage m = switch (in.readUnsignedByte()) {
            case SOURCE -> {
                String url = AvProtocol.readUTF(in);
                if (url.length() > MAX_URL) throw new IOException("address of " + url.length());
                yield new Source(url);
            }
            case OFFER -> new Offer(readHash(in));
            case WANT -> new Want(readHash(in));
            case FILE -> new File(readHash(in), AvProtocol.readBytes(in, MAX_FILE));
            case HAVE -> new Have(readHash(in));
            case GONE -> new Gone(readHash(in));
            case SHOW -> new Show(in.readInt(), readHash(in), Angles.read(in), Appearance.read(in), readPlaying(in));
            case STATE -> new State(in.readInt(), readPlaying(in));
            case TURN -> new Turn(in.readInt(), Angles.read(in));
            case LOOK -> new Look(in.readInt(), Appearance.read(in));
            case HIDE -> new Hide(in.readInt());
            case CANT -> new Cant(in.readInt());
            case ACTIVE -> new Active(in.readBoolean());
            default -> null;
        };
        if (m != null) AvProtocol.end(in);
        return m;
    }

    private static void writeHash(DataOutputStream out, String hash) throws IOException {
        out.write(HexFormat.of().parseHex(hash), 0, HASH_BYTES);
    }

    private static String readHash(DataInputStream in) throws IOException {
        byte[] hash = new byte[HASH_BYTES];
        in.readFully(hash);
        return HexFormat.of().formatHex(hash);
    }

    private static void writePlaying(DataOutputStream out, List<Playing> playing) throws IOException {
        out.writeByte(playing.size());
        for (Playing p : playing) {
            out.writeShort(p.animation);
            out.writeByte(p.phase.ordinal() | (p.overrides ? 4 : 0) | (p.pauses ? 8 : 0));
            for (float f : new float[]{p.time, p.speed, p.in, p.out, p.inSeconds, p.outSeconds}) out.writeFloat(f);
        }
    }

    private static List<Playing> readPlaying(DataInputStream in) throws IOException {
        int n = in.readUnsignedByte();
        if (n > MAX_PLAYING) throw new IOException("plays " + n);
        List<Playing> playing = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Playing p = new Playing(in.readUnsignedShort());
            int flags = in.readUnsignedByte();
            if ((flags & 3) > 2) throw new IOException("no such phase");
            p.phase = Playing.Phase.values()[flags & 3];
            p.overrides = (flags & 4) != 0;
            p.pauses = (flags & 8) != 0;
            p.time = finite(in);
            p.speed = finite(in);
            p.in = finite(in);
            p.out = finite(in);
            p.inSeconds = finite(in);
            p.outSeconds = finite(in);
            playing.add(p);
        }
        return playing;
    }

    private static float finite(DataInputStream in) throws IOException {
        float f = in.readFloat();
        if (!Float.isFinite(f)) throw new IOException("not a number");
        return f;
    }
}
