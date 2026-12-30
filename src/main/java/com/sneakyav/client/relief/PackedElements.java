package com.sneakyav.client.relief;

import com.mojang.math.Quadrant;
import net.minecraft.client.resources.model.cuboid.CuboidFace;
import net.minecraft.client.resources.model.cuboid.CuboidModelElement;
import net.minecraft.client.resources.model.cuboid.CuboidRotation;
import net.minecraft.core.Direction;
import org.joml.Vector3f;
import org.joml.Vector3fc;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * The boxes of a model as its file has them, packed until the model is made of them. While packs load, Minecraft first
 * reads all models and only then makes them, and with LoM's packs the boxes in between are most of what Java holds: about
 * 200 bytes for each face become 5. What comes out is what went in, to the bit. Any thread.
 */
public final class PackedElements extends AbstractList<CuboidModelElement> {
    /** Fewer boxes aren't worth it. */
    private static final int FEW = 4;
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Direction.Axis[] AXES = Direction.Axis.values();
    private static final Quadrant[] QUADRANTS = Quadrant.values();
    private static final int ROTATED = 1, EULER = 2, RESCALED = 4;

    private final int size;
    private final byte[] packed;

    /** {@code elements} themselves if they are few, or hold something that only another mod knows. */
    public static List<CuboidModelElement> of(List<CuboidModelElement> elements) {
        if (!ItemModels.ON || elements.size() < FEW || !elements.stream().allMatch(PackedElements::known)) return elements;
        return new PackedElements(elements);
    }

    private static boolean known(CuboidModelElement element) {
        CuboidRotation rotation = element.rotation();
        return rotation == null || rotation.value() instanceof CuboidRotation.EulerXYZRotation || rotation.value() instanceof CuboidRotation.SingleAxisRotation;
    }

    private PackedElements(List<CuboidModelElement> elements) {
        size = elements.size();
        Map<String, Integer> textures = new HashMap<>();
        for (CuboidModelElement element : elements) {
            for (CuboidFace face : element.faces().values()) textures.putIfAbsent(face.texture(), textures.size());
        }
        String[] names = new String[textures.size()];
        textures.forEach((name, id) -> names[id] = name);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(64 + size * 24);
        Deflater deflater = new Deflater(Deflater.BEST_SPEED, true);
        try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(bytes, deflater, 4096))) {
            out.writeInt(names.length);
            for (String name : names) {
                byte[] utf = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                out.writeInt(utf.length);
                out.write(utf);
            }
            for (CuboidModelElement element : elements) write(out, element, textures);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            deflater.end();
        }
        packed = bytes.toByteArray();
    }

    private static void write(DataOutputStream out, CuboidModelElement element, Map<String, Integer> textures) throws IOException {
        write(out, element.from());
        write(out, element.to());
        CuboidRotation rotation = element.rotation();
        if (rotation == null) {
            out.writeByte(0);
        } else {
            boolean euler = rotation.value() instanceof CuboidRotation.EulerXYZRotation;
            out.writeByte(ROTATED | (euler ? EULER : 0) | (rotation.rescale() ? RESCALED : 0));
            write(out, rotation.origin());
            if (rotation.value() instanceof CuboidRotation.EulerXYZRotation(float x, float y, float z)) {
                write(out, x, y, z);
            } else if (rotation.value() instanceof CuboidRotation.SingleAxisRotation(Direction.Axis axis, float angle)) {
                out.writeByte(axis.ordinal());
                write(out, angle);
            }
        }
        write(out, element.shadeDirectionOverride());
        out.writeInt(element.lightEmission());
        out.writeByte(element.faces().size());
        for (Map.Entry<Direction, CuboidFace> entry : element.faces().entrySet()) {
            CuboidFace face = entry.getValue();
            write(out, entry.getKey());
            write(out, face.cullForDirection());
            out.writeInt(face.tintIndex());
            out.writeInt(textures.get(face.texture()));
            out.writeByte(face.rotation().ordinal());
            CuboidFace.UVs uvs = face.uvs();
            out.writeBoolean(uvs != null);
            if (uvs != null) write(out, uvs.minU(), uvs.minV(), uvs.maxU(), uvs.maxV());
        }
    }

    private static void write(DataOutputStream out, Vector3fc v) throws IOException {
        write(out, v.x(), v.y(), v.z());
    }

    private static void write(DataOutputStream out, float... numbers) throws IOException {
        for (float number : numbers) out.writeInt(Float.floatToRawIntBits(number));
    }

    private static void write(DataOutputStream out, Direction direction) throws IOException {
        out.writeByte(direction == null ? -1 : direction.ordinal());
    }

    private List<CuboidModelElement> unpack() {
        Inflater inflater = new Inflater(true);
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(
                new InflaterInputStream(new java.io.ByteArrayInputStream(packed), inflater, 4096)))) {
            String[] names = new String[in.readInt()];
            for (int i = 0; i < names.length; i++) names[i] = new String(in.readNBytes(in.readInt()), java.nio.charset.StandardCharsets.UTF_8);
            List<CuboidModelElement> elements = new ArrayList<>(size);
            for (int i = 0; i < size; i++) elements.add(element(in, names));
            return elements;
        } catch (IOException e) {
            throw new IllegalStateException("A packed model is broken", e);
        } finally {
            inflater.end();
        }
    }

    private static CuboidModelElement element(DataInputStream in, String[] names) throws IOException {
        Vector3f from = vector(in), to = vector(in);
        int flags = in.readByte();
        CuboidRotation rotation = null;
        if ((flags & ROTATED) != 0) {
            Vector3f origin = vector(in);
            CuboidRotation.RotationValue value = (flags & EULER) != 0 ? new CuboidRotation.EulerXYZRotation(number(in), number(in), number(in))
                    : new CuboidRotation.SingleAxisRotation(AXES[in.readByte()], number(in));
            rotation = new CuboidRotation(origin, value, (flags & RESCALED) != 0);
        }
        Direction shade = direction(in);
        int light = in.readInt();
        Map<Direction, CuboidFace> faces = new EnumMap<>(Direction.class);
        for (int n = in.readByte(); n > 0; n--) {
            Direction side = direction(in), cull = direction(in);
            int tint = in.readInt();
            String texture = names[in.readInt()];
            Quadrant turned = QUADRANTS[in.readByte()];
            faces.put(side, new CuboidFace(cull, tint, texture, in.readBoolean() ? new CuboidFace.UVs(number(in), number(in), number(in), number(in)) : null, turned));
        }
        return new CuboidModelElement(from, to, faces, rotation, shade, light);
    }

    private static float number(DataInputStream in) throws IOException {
        return Float.intBitsToFloat(in.readInt());
    }

    private static Vector3f vector(DataInputStream in) throws IOException {
        return new Vector3f(number(in), number(in), number(in));
    }

    private static Direction direction(DataInputStream in) throws IOException {
        int ordinal = in.readByte();
        return ordinal < 0 ? null : DIRECTIONS[ordinal];
    }

    @Override
    public int size() {
        return size;
    }

    /** Slow: whoever wants all of them iterates. */
    @Override
    public CuboidModelElement get(int index) {
        return unpack().get(index);
    }

    @Override
    public Iterator<CuboidModelElement> iterator() {
        return unpack().iterator();
    }

    @Override
    public Object[] toArray() {
        return unpack().toArray();
    }

    /** For tests and measuring. */
    int packedBytes() {
        return packed.length;
    }
}
