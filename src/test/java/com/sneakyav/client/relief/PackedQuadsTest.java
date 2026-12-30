package com.sneakyav.client.relief;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class PackedQuadsTest {
    private final Random random = new Random(3);

    private float number(boolean alike) {
        return switch (alike ? 0 : random.nextInt(12)) {
            case 1 -> -0f;
            case 2 -> Float.NaN;
            case 3 -> Float.NEGATIVE_INFINITY;
            case 4, 5, 6, 7 -> Float.intBitsToFloat(random.nextInt());
            default -> random.nextInt(33) / 16f;
        };
    }

    private Vector3f corner(boolean alike) {
        return new Vector3f(number(alike), number(alike), number(alike));
    }

    private List<BakedQuad> quads(int count, boolean alike) {
        List<BakedQuad> quads = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            quads.add(new BakedQuad(corner(alike), corner(alike), corner(alike), corner(alike), uv(alike), uv(alike), uv(alike), uv(alike),
                    random.nextInt(9) == 0 ? null : Direction.values()[random.nextInt(6)], null));
        }
        return quads;
    }

    private long uv(boolean alike) {
        return alike ? (long) Float.floatToRawIntBits(number(true)) << 32 | Float.floatToRawIntBits(number(true)) : random.nextLong();
    }

    private static List<Object> bits(BakedQuad quad) {
        List<Object> bits = new ArrayList<>();
        for (int c = 0; c < 4; c++) {
            bits.add(Float.floatToRawIntBits(quad.position(c).x()));
            bits.add(Float.floatToRawIntBits(quad.position(c).y()));
            bits.add(Float.floatToRawIntBits(quad.position(c).z()));
            bits.add(quad.packedUV(c));
        }
        bits.add(String.valueOf(quad.direction()));
        return bits;
    }

    @Test
    void comesOutAsItWentIn() {
        // with 1, 2 and 3 bytes for which number it is
        for (int count : new int[] {1, 7, 8, 9, 60, 700, 9000}) {
            for (boolean alike : new boolean[] {true, false}) {
                List<BakedQuad> quads = quads(count, alike), packed = PackedQuads.of(quads);
                assertEquals(count < 8, packed == quads);
                assertEquals(count, packed.size());
                int i = 0;
                for (BakedQuad quad : packed) assertEquals(bits(quads.get(i++)), bits(quad));
                assertEquals(count, i);
                assertEquals(bits(quads.get(count - 1)), bits(packed.get(count - 1)));
                assertSame(packed.get(0), packed.get(0));
            }
        }
    }

    @Test
    void ordinaryModelsGetSmall() {
        PackedQuads packed = (PackedQuads) PackedQuads.of(quads(500, true));
        assertTrue(packed.packedBytes() < 500 * 25, packed.packedBytes() + " bytes");
    }

    /** A sheet whose textures are all {@code generation} further to the right, and on their way in generation 2. */
    private static final class Moving implements Places {
        int generation, asked;

        @Override
        public int generation() {
            return generation;
        }

        @Override
        public boolean moves(TextureAtlasSprite sprite) {
            return true;
        }

        @Override
        public boolean place(BakedQuad[] quads) {
            asked++;
            for (int i = 0; i < quads.length; i++) {
                BakedQuad q = quads[i];
                quads[i] = new BakedQuad(q.position0(), q.position1(), q.position2(), q.position3(), q.packedUV0() + generation,
                        q.packedUV1(), q.packedUV2(), q.packedUV3(), q.direction(), q.materialInfo());
            }
            return generation != 2;
        }
    }

    @Test
    void followsTheSheet() {
        Moving sheet = new Moving();
        Places.NOW.places = sheet;
        try {
            BakedQuad.MaterialInfo material = new BakedQuad.MaterialInfo(null, null, null, null, null, 0, null, 0);
            for (int count : new int[] {1, 7, 8, 40}) {
                List<BakedQuad> quads = quads(count, true).stream().map(q -> new BakedQuad(q.position0(), q.position1(), q.position2(), q.position3(),
                        q.packedUV0(), q.packedUV1(), q.packedUV2(), q.packedUV3(), q.direction(), material)).toList();
                sheet.generation = 0;
                sheet.asked = 0;
                PackedQuads packed = assertInstanceOf(PackedQuads.class, PackedQuads.of(quads));
                assertArrayEquals(new Object[] {material}, packed.materials());
                for (int generation : new int[] {0, 1, 2, 3}) {
                    sheet.generation = generation;
                    for (int time = 0; time < 2; time++) {
                        int i = 0;
                        for (BakedQuad quad : packed) assertEquals(quads.get(i++).packedUV0() + generation, quad.packedUV0()); // always from the first place
                    }
                }
                assertEquals(5, sheet.asked); // once each, and again for the one on its way
            }
        } finally {
            Places.NOW.places = null;
        }
    }
}
