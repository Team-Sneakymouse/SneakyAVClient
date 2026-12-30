package com.sneakyav.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.LongPredicate;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * One creature: its bones, their faces and its animations, as the server's plugin makes them out of a ModelEngine
 * blueprint and the mod draws them. Lengths are in blocks and angles in radians. The pictures are files of their own,
 * because creatures share them.
 *
 * <p>Files travel zipped and are named by the SHA-256 of what is in them, so the same creature has the same name
 * whatever zipped it.
 */
public record ModelFile(List<Texture> textures, List<Bone> bones, List<Animation> animations) {
    public static final int MAGIC = 0x534E4D33;
    /** What a file may unpack to: the largest of LoM's creatures takes a tenth. */
    private static final int MAX_BYTES = 16 << 20;
    public static final int MAX_FACES = 65536;
    private static final int MAX_TEXTURES = 64, MAX_BONES = 1024, MAX_ANIMATIONS = 1024, MAX_KEYS = 65536;

    /**
     * A picture, and if it holds several {@code frames}, one below the other, how long each stays and in what {@code order} they
     * come. {@code blends}: one goes over into the next.
     */
    public record Texture(String hash, int frames, int ticks, boolean blends, byte[] order) {

        /** Two that use one picture the same way share it. */
        public String key() {
            return hash + "-" + frames + "-" + ticks + (blends ? "-blends" : "") + (order.length == 0 ? "" : "-" + HexFormat.of().formatHex(order));
        }

        /** The frame to show, in a strip of {@code steps}: more than {@code frames} if those between were worked out. */
        public int step(long tick, int steps) {
            if (steps != frames) return (int) (tick % steps);
            int n = (int) (tick / ticks % (order.length == 0 ? frames : order.length));
            return order.length == 0 ? n : order[n] & 255;
        }
    }

    /** {@code parent}: -1 or an earlier bone. {@code at} and {@code turned} are relative to it, before any animation. */
    public record Bone(String name, int parent, float[] at, float[] turned, List<Face> faces) {

        /** Looks where the creature looks. */
        public boolean head() {
            return name.startsWith("h_");
        }
    }

    /** {@code corners}: x, y, z, u, v of each of the four. */
    public record Face(int texture, boolean translucent, float[] corners, float[] normal) {
    }

    /** {@code tracks[bone][POSITION, ROTATION or SCALE]}: null where the animation leaves it alone. */
    public record Animation(String name, Loop loop, float length, Track[][] tracks) {
    }

    public enum Loop {ONCE, HOLD, LOOP}

    public static final int POSITION = 0, ROTATION = 1, SCALE = 2;

    /** How it goes on from a key. A curve also bends the way to it. */
    public enum Way {STRAIGHT, CURVE, STEP}

    /** Keyframes: {@code to[3 * i]} is where key {@code i} is reached from before, {@code from[3 * i]} where it goes on. */
    public record Track(float[] times, Way[] ways, float[] to, float[] from) {

        /** What it is at {@code time}, into {@code value}. */
        public void at(float time, float[] value) {
            int found = Arrays.binarySearch(times, time);
            int next = found < 0 ? -found - 1 : found + 1;
            while (next < times.length && times[next] <= time) next++; // keys at the same time: the last counts
            if (next == 0) {
                System.arraycopy(to, 0, value, 0, 3);
                return;
            }
            int last = next - 1;
            if (next == times.length || ways[last] == Way.STEP) {
                System.arraycopy(from, 3 * last, value, 0, 3);
                return;
            }
            float f = (time - times[last]) / (times[next] - times[last]);
            boolean curve = ways[last] == Way.CURVE || ways[next] == Way.CURVE;
            for (int i = 0; i < 3; i++) {
                float a = from[3 * last + i], b = to[3 * next + i];
                if (!curve) {
                    value[i] = a + (b - a) * f;
                    continue;
                }
                // Catmull-Rom; the first and last keys stand in for those before and after them
                float before = last == 0 ? a : from[3 * (last - 1) + i], after = next + 1 == times.length ? b : to[3 * (next + 1) + i];
                value[i] = 0.5F * (2 * a + (b - before) * f + (2 * before - 5 * a + 4 * b - after) * f * f + (3 * a - before - 3 * b + after) * f * f * f);
            }
        }
    }

    /** What is in a file, as {@link #zip} packed it. */
    public static byte[] unzip(byte[] file) throws IOException {
        byte[] bytes;
        try (GZIPInputStream unzip = new GZIPInputStream(new ByteArrayInputStream(file))) {
            bytes = unzip.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("larger than " + MAX_BYTES);
        return bytes;
    }

    public static byte[] zip(byte[] bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream zip = new GZIPOutputStream(out)) {
            zip.write(bytes);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    /** A file's name: the SHA-256 of a model's bytes before they are zipped, or of a picture. */
    public static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ModelFile read(byte[] bytes) throws IOException {
        return read(bytes, n -> true);
    }

    /** {@code bytes}: unzipped. {@code room}: takes about as many bytes as the model needs in memory, or says there are none left. */
    public static ModelFile read(byte[] bytes, LongPredicate room) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException("larger than " + MAX_BYTES);
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != MAGIC) throw new IOException("not a model");
        if (!room.test(3L * bytes.length)) throw new IOException("no memory left for it");
        List<Texture> textures = new ArrayList<>();
        for (int n = count(in, MAX_TEXTURES); n > 0; n--) {
            String hash = HexFormat.of().formatHex(exactly(in, 32));
            int frames = in.readUnsignedByte(), ticks = in.readUnsignedByte();
            boolean blends = in.readBoolean();
            byte[] order = exactly(in, in.readUnsignedByte());
            if (frames == 0 || ticks == 0) throw new IOException("a picture without frames");
            for (byte frame : order) if ((frame & 255) >= frames) throw new IOException("no frame " + (frame & 255));
            textures.add(new Texture(hash, frames, ticks, blends && frames > 1 && ticks > 1 && order.length == 0, order));
        }
        List<Bone> bones = new ArrayList<>();
        int faces = 0;
        for (int n = count(in, MAX_BONES); n > 0; n--) {
            String name = in.readUTF();
            int parent = in.readShort();
            if (parent < -1 || parent >= bones.size()) throw new IOException("bone " + name + " comes before its parent");
            float[] at = floats(in, 3), turned = floats(in, 3);
            List<Face> own = new ArrayList<>();
            for (int m = count(in, MAX_FACES - faces); m > 0; m--) {
                int texture = in.readUnsignedByte();
                if (texture >= textures.size()) throw new IOException("no texture " + texture);
                own.add(new Face(texture, in.readBoolean(), floats(in, 20), floats(in, 3)));
                faces++;
            }
            bones.add(new Bone(name, parent, at, turned, own));
        }
        List<Animation> animations = new ArrayList<>();
        int plays = count(in, MAX_ANIMATIONS);
        if (!room.test(40L * plays * bones.size())) throw new IOException("no memory left for it"); // the table of tracks
        for (int n = plays; n > 0; n--) {
            String name = in.readUTF();
            int loop = in.readUnsignedByte();
            if (loop >= Loop.values().length) throw new IOException("no loop mode " + loop);
            float length = floats(in, 1)[0] + 0F; // no -0, which counts as less than 0 in places
            if (length < 0) throw new IOException("lasts " + length);
            Track[][] tracks = new Track[bones.size()][3];
            for (int m = count(in, bones.size() * 3); m > 0; m--) {
                int bone = in.readUnsignedShort(), channel = in.readUnsignedByte(), keys = count(in, MAX_KEYS);
                if (bone >= bones.size() || channel > SCALE || keys == 0) throw new IOException("bad track");
                float[] times = floats(in, keys);
                Way[] ways = new Way[keys];
                for (int i = 0; i < keys; i++) {
                    int way = in.readUnsignedByte();
                    if (way >= Way.values().length) throw new IOException("no way " + way);
                    ways[i] = Way.values()[way];
                }
                float[] to = floats(in, 3 * keys), from = floats(in, 3 * keys);
                for (int i = 1; i < keys; i++) if (times[i] < times[i - 1]) throw new IOException("keys out of order");
                tracks[bone][channel] = new Track(times, ways, to, from);
            }
            animations.add(new Animation(name, Loop.values()[loop], length, tracks));
        }
        if (in.read() != -1) throw new IOException("trailing bytes");
        return new ModelFile(List.copyOf(textures), List.copyOf(bones), List.copyOf(animations));
    }

    /** What {@link #read} reads; refuses what that would refuse for its size. */
    public byte[] write() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(MAGIC);
        size(out, textures.size(), MAX_TEXTURES);
        for (Texture t : textures) {
            out.write(HexFormat.of().parseHex(t.hash));
            out.writeByte(t.frames);
            out.writeByte(t.ticks);
            out.writeBoolean(t.blends);
            out.writeByte(t.order.length);
            out.write(t.order);
        }
        size(out, bones.size(), MAX_BONES);
        int faces = 0;
        for (Bone bone : bones) {
            out.writeUTF(bone.name);
            out.writeShort(bone.parent);
            floats(out, bone.at);
            floats(out, bone.turned);
            size(out, bone.faces.size(), MAX_FACES - faces);
            faces += bone.faces.size();
            for (Face face : bone.faces) {
                out.writeByte(face.texture);
                out.writeBoolean(face.translucent);
                floats(out, face.corners);
                floats(out, face.normal);
            }
        }
        size(out, animations.size(), MAX_ANIMATIONS);
        for (Animation a : animations) {
            out.writeUTF(a.name);
            out.writeByte(a.loop.ordinal());
            out.writeFloat(a.length);
            int tracks = 0;
            for (Track[] bone : a.tracks) for (Track t : bone) if (t != null) tracks++;
            out.writeInt(tracks);
            for (int bone = 0; bone < a.tracks.length; bone++) {
                for (int channel = 0; channel <= SCALE; channel++) {
                    Track t = a.tracks[bone][channel];
                    if (t == null) continue;
                    out.writeShort(bone);
                    out.writeByte(channel);
                    size(out, t.times.length, MAX_KEYS);
                    floats(out, t.times);
                    for (Way way : t.ways) out.writeByte(way.ordinal());
                    floats(out, t.to);
                    floats(out, t.from);
                }
            }
        }
        if (bytes.size() > MAX_BYTES) throw new IOException("larger than " + MAX_BYTES);
        return bytes.toByteArray();
    }

    private static void size(DataOutputStream out, int n, int max) throws IOException {
        if (n > max) throw new IOException("list of " + n + " over " + max);
        out.writeInt(n);
    }

    private static void floats(DataOutputStream out, float[] floats) throws IOException {
        for (float f : floats) out.writeFloat(f);
    }

    private static int count(DataInputStream in, int max) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > max || n > in.available()) throw new IOException("list of " + n);
        return n;
    }

    private static byte[] exactly(DataInputStream in, int n) throws IOException {
        byte[] bytes = new byte[n];
        in.readFully(bytes);
        return bytes;
    }

    private static float[] floats(DataInputStream in, int n) throws IOException {
        if ((long) n * 4 > in.available()) throw new IOException("ends early");
        float[] floats = new float[n];
        for (int i = 0; i < n; i++) if (!Float.isFinite(floats[i] = in.readFloat())) throw new IOException("not a number");
        return floats;
    }
}
