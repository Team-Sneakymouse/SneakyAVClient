package com.sneakyav.client.relief;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.lang.ref.SoftReference;
import java.nio.ByteBuffer;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * The faces of a model, packed until somebody looks at them: about 110 bytes for each become 10 to 20. A model repeats
 * the same few numbers over and over, so each is written once and the faces say which. What comes out is what went in, to
 * the bit, but for where their textures are now ({@link Places}). Unpacked faces stay for as long as Java has memory to
 * spare. Any thread.
 */
public final class PackedQuads extends AbstractList<BakedQuad> implements RandomAccess {
    /** Fewer faces aren't worth it. */
    private static final int FEW = 8;
    private static final Direction[] DIRECTIONS = Direction.values();
    /** Per face: 4 corners of 3 numbers, and 4 places on the texture of 2. */
    private static final int NUMBERS = 4 * 3 + 4 * 2;

    private final int size;
    /** Bytes before packing. */
    private final int length;
    private final byte[] packed;
    /** In place of {@link #packed} if they are few. */
    private final BakedQuad[] few;
    private final BakedQuad.MaterialInfo[] materials;
    private volatile SoftReference<Open> open;

    /** {@code generation} is that of {@link Places}. */
    private record Open(BakedQuad[] quads, int generation) {
    }

    static List<BakedQuad> of(List<BakedQuad> quads) {
        if (quads.size() >= FEW) return new PackedQuads(quads);
        Places places = Places.NOW.places;
        if (places == null || quads.stream().noneMatch(quad -> places.moves(quad.materialInfo().sprite()))) return quads;
        return new PackedQuads(quads.toArray(BakedQuad[]::new));
    }

    private PackedQuads(BakedQuad[] few) {
        this.few = few;
        size = few.length;
        length = 0;
        packed = null;
        materials = Arrays.stream(few).map(BakedQuad::materialInfo).distinct().toArray(BakedQuad.MaterialInfo[]::new);
    }

    private PackedQuads(List<BakedQuad> quads) {
        size = quads.size();
        Int2IntOpenHashMap known = new Int2IntOpenHashMap();
        known.defaultReturnValue(-1);
        int[] numbers = new int[64];
        int[] which = new int[size * NUMBERS];
        int[] material = new int[size];
        Map<BakedQuad.MaterialInfo, Integer> materialIds = new IdentityHashMap<>();
        List<BakedQuad.MaterialInfo> materialList = new ArrayList<>();
        int q = 0;
        for (BakedQuad quad : quads) {
            for (int n = 0; n < NUMBERS; n++) {
                int number = number(quad, n);
                int id = known.get(number);
                if (id < 0) {
                    known.put(number, id = known.size());
                    if (id == numbers.length) numbers = Arrays.copyOf(numbers, id * 2);
                    numbers[id] = number;
                }
                which[n * size + q] = id; // the same number of all faces together: they are alike
            }
            Integer id = materialIds.putIfAbsent(quad.materialInfo(), materialList.size());
            if (id == null) materialList.add(quad.materialInfo());
            material[q++] = id == null ? materialList.size() - 1 : id;
        }
        materials = materialList.toArray(BakedQuad.MaterialInfo[]::new);

        int width = width(known.size()), materialWidth = width(materials.length);
        length = 4 + 4 * known.size() + width * which.length + materialWidth * size + size;
        ByteBuffer out = ByteBuffer.allocate(length).putInt(known.size());
        for (int i = 0; i < known.size(); i++) out.putInt(numbers[i]);
        write(out, which, width);
        write(out, material, materialWidth);
        for (BakedQuad quad : quads) out.put((byte) (quad.direction() == null ? -1 : quad.direction().ordinal()));
        packed = deflate(out.array());
        few = null;
    }

    /** What the faces look like, each once. */
    public BakedQuad.MaterialInfo[] materials() {
        return materials;
    }

    private static int number(BakedQuad quad, int n) {
        if (n < 12) {
            Vector3fc corner = quad.position(n / 3);
            return Float.floatToRawIntBits(n % 3 == 0 ? corner.x() : n % 3 == 1 ? corner.y() : corner.z());
        }
        long uv = quad.packedUV((n - 12) / 2);
        return (int) (n % 2 == 0 ? uv >>> 32 : uv);
    }

    private BakedQuad[] open() {
        SoftReference<Open> reference = open;
        Open now = reference == null ? null : reference.get();
        Places places = Places.NOW.places;
        int generation = places == null ? 0 : places.generation();
        if (now != null && now.generation == generation) return now.quads;
        BakedQuad[] quads = few == null ? unpack() : few.clone();
        if (places == null || places.place(quads)) open = new SoftReference<>(new Open(quads, generation));
        return quads;
    }

    private BakedQuad[] unpack() {
        ByteBuffer in = ByteBuffer.wrap(inflate(packed, length));
        int[] numbers = new int[in.getInt()];
        for (int i = 0; i < numbers.length; i++) numbers[i] = in.getInt();
        int[] which = read(in, size * NUMBERS, width(numbers.length));
        int[] material = read(in, size, width(materials.length));
        BakedQuad[] quads = new BakedQuad[size];
        Vector3f[] corners = new Vector3f[4];
        long[] uvs = new long[4];
        for (int q = 0; q < size; q++) {
            for (int c = 0; c < 4; c++) {
                corners[c] = new Vector3f(Float.intBitsToFloat(numbers[which[c * 3 * size + q]]),
                        Float.intBitsToFloat(numbers[which[(c * 3 + 1) * size + q]]), Float.intBitsToFloat(numbers[which[(c * 3 + 2) * size + q]]));
                uvs[c] = (long) numbers[which[(12 + c * 2) * size + q]] << 32 | numbers[which[(13 + c * 2) * size + q]] & 0xFFFFFFFFL;
            }
            byte direction = in.get();
            quads[q] = new BakedQuad(corners[0], corners[1], corners[2], corners[3], uvs[0], uvs[1], uvs[2], uvs[3],
                    direction < 0 ? null : DIRECTIONS[direction], materials[material[q]]);
        }
        return quads;
    }

    /** Bytes for a number below {@code count}. */
    private static int width(int count) {
        return count <= 1 ? 0 : count <= 1 << 8 ? 1 : count <= 1 << 16 ? 2 : count <= 1 << 24 ? 3 : 4;
    }

    /** All first bytes, then all second ones. */
    private static void write(ByteBuffer out, int[] values, int width) {
        for (int b = 0; b < width; b++) for (int value : values) out.put((byte) (value >>> 8 * b));
    }

    private static int[] read(ByteBuffer in, int count, int width) {
        int[] values = new int[count];
        for (int b = 0; b < width; b++) for (int i = 0; i < count; i++) values[i] |= (in.get() & 255) << 8 * b;
        return values;
    }

    private static byte[] deflate(byte[] bytes) {
        try (Deflater deflater = new Deflater(Deflater.BEST_SPEED, true)) {
            deflater.setInput(bytes);
            deflater.finish();
            byte[] out = new byte[bytes.length / 4 + 64];
            int n = 0;
            while (!deflater.finished()) {
                if (n == out.length) out = Arrays.copyOf(out, n * 2);
                n += deflater.deflate(out, n, out.length - n);
            }
            return Arrays.copyOf(out, n);
        }
    }

    private static byte[] inflate(byte[] bytes, int length) {
        try (Inflater inflater = new Inflater(true)) {
            inflater.setInput(bytes);
            byte[] out = new byte[length];
            int n = 0;
            while (n < length) {
                int more = inflater.inflate(out, n, length - n);
                if (more == 0) throw new IllegalStateException("A packed model is short");
                n += more;
            }
            return out;
        } catch (DataFormatException e) {
            throw new IllegalStateException("A packed model is broken", e);
        }
    }

    /** For tests and measuring. */
    int packedBytes() {
        return packed == null ? 0 : packed.length;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public BakedQuad get(int index) {
        return open()[index];
    }

    /** Asks once for all of them. */
    @Override
    public Iterator<BakedQuad> iterator() {
        return Arrays.asList(open()).iterator();
    }
}
