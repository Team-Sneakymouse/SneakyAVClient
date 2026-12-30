package com.sneakyav.client.relief;

import com.mojang.math.Quadrant;
import net.minecraft.client.resources.model.cuboid.CuboidFace;
import net.minecraft.client.resources.model.cuboid.CuboidModelElement;
import net.minecraft.client.resources.model.cuboid.CuboidRotation;
import net.minecraft.core.Direction;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class PackedElementsTest {
    private final Random random = new Random(5);

    private float number() {
        return random.nextInt(7) == 0 ? random.nextFloat() * 48 - 16 : random.nextInt(49) - 16;
    }

    private Vector3f vector() {
        return new Vector3f(number(), number(), number());
    }

    private Direction direction() {
        return random.nextInt(4) == 0 ? null : Direction.values()[random.nextInt(6)];
    }

    private CuboidModelElement element(int i) {
        Map<Direction, CuboidFace> faces = new EnumMap<>(Direction.class);
        for (Direction side : Direction.values()) {
            if (random.nextInt(3) == 0) continue;
            faces.put(side, new CuboidFace(direction(), random.nextInt(4) - 1, "#" + random.nextInt(5) + (i % 9 == 0 ? "é" : ""),
                    random.nextInt(5) == 0 ? null : new CuboidFace.UVs(number(), number(), number(), number()), Quadrant.values()[random.nextInt(4)]));
        }
        CuboidRotation rotation = switch (i % 3) {
            case 0 -> null;
            case 1 -> new CuboidRotation(vector(), new CuboidRotation.SingleAxisRotation(Direction.Axis.values()[random.nextInt(3)], number()), random.nextBoolean());
            default -> new CuboidRotation(vector(), new CuboidRotation.EulerXYZRotation(number(), number(), number()), random.nextBoolean());
        };
        return new CuboidModelElement(vector(), vector(), faces, rotation, direction(), random.nextInt(16));
    }

    private List<CuboidModelElement> elements(int count) {
        List<CuboidModelElement> elements = new ArrayList<>();
        for (int i = 0; i < count; i++) elements.add(element(i));
        return elements;
    }

    @Test
    void comesOutAsItWentIn() {
        for (int count : new int[] {4, 5, 300, 3000}) {
            List<CuboidModelElement> elements = elements(count), packed = PackedElements.of(elements);
            assertInstanceOf(PackedElements.class, packed);
            assertEquals(count, packed.size());
            assertEquals(elements, List.copyOf(packed)); // records of records: every number counts
            assertEquals(elements.get(count - 1), packed.get(count - 1));
        }
    }

    @Test
    void facesKeepTheirOrder() {
        CuboidModelElement element = PackedElements.of(elements(20)).get(7);
        List<Direction> sides = new ArrayList<>(element.faces().keySet());
        assertEquals(sides.stream().sorted().toList(), sides);
    }

    @Test
    void isMuchSmaller() {
        CuboidModelElement one = element(1);
        PackedElements packed = (PackedElements) PackedElements.of(java.util.Collections.nCopies(500, one));
        assertTrue(packed.packedBytes() < 2000, packed.packedBytes() + " bytes");
    }

    @Test
    void leavesAloneWhatItDoesNotKnow() {
        List<CuboidModelElement> few = elements(3);
        assertSame(few, PackedElements.of(few));
        List<CuboidModelElement> strange = elements(8);
        strange.set(5, new CuboidModelElement(vector(), vector(), Map.of(), new CuboidRotation(vector(), org.joml.Matrix4f::new, false), null, 0));
        assertSame(strange, PackedElements.of(strange));
    }
}
