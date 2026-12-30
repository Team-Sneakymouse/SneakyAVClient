package com.sneakyav.client.relief;

import org.junit.jupiter.api.Test;

import java.nio.IntBuffer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class HalvesTest {
    private static final int RED = 0xFF0000FF, BLUE = 0xFFFF0000, NONE = 0;

    @Test
    void fourPixelsBecomeOne() {
        int[] out = new int[2];
        Halves.halve(IntBuffer.wrap(new int[]{RED, RED, BLUE, BLUE, RED, RED, BLUE, BLUE}), 4, 2, IntBuffer.wrap(out));
        assertArrayEquals(new int[]{RED, BLUE}, out);
        assertEquals(0xFF800080, Halves.pixel(RED, BLUE, RED, BLUE));
    }

    @Test
    void edgesStaySharpAndKeepTheirColor() {
        assertEquals(RED, Halves.pixel(RED, RED, NONE, NONE));
        assertEquals(NONE, Halves.pixel(RED, NONE, NONE, NONE));
        assertEquals(RED, Halves.pixel(RED, RED, 0x00FFFFFF, RED)); // white, but see-through
    }

    @Test
    void halfSeeThroughStaysSo() {
        assertEquals(0x800000FF, Halves.pixel(0x800000FF, 0x800000FF, 0x800000FF, 0x800000FF));
        assertEquals(0x600000FF, Halves.pixel(0x800000FF, RED, NONE, NONE));
        assertEquals(NONE, Halves.pixel(0x010000FF, NONE, NONE, NONE));
    }

    @Test
    void howOftenBothSidesCanBeHalved() {
        assertEquals(16, Halves.even(240, 224));
        assertEquals(2, Halves.even(256, 202));
        assertEquals(1, Halves.even(17, 32));
    }

    @Test
    void thinLettersSufferAndThickOnesDont() {
        int[] thin = new int[64 * 64], thick = new int[64 * 64], label = new int[64 * 64];
        for (int i = 0; i < thin.length; i++) {
            int x = i % 64, y = i / 64;
            thin[i] = x % 2 == 0 ? 0xFFFFFFFF : 0xFF000000;
            thick[i] = x / 4 % 2 == 0 ? 0xFFFFFFFF : 0xFF000000;
            label[i] = y < 8 && x < 40 ? thin[i] : RED;
        }
        assertEquals(64, Halves.damage(IntBuffer.wrap(thin), 64, 64));
        assertEquals(0, Halves.damage(IntBuffer.wrap(thick), 64, 64));
        assertEquals(32, Halves.damage(IntBuffer.wrap(label), 64, 64)); // half of each patch it's on
        assertEquals(0, Halves.damage(IntBuffer.wrap(new int[4]), 2, 2));
    }

    @Test
    void halvesNoMoreThanItTakes() {
        List<Integer> areas = List.of(400, 400, 100, 100);
        // 1100 with 100 that can't be halved; one less 300 is 800 of at most 900
        assertEquals(1, Halves.count(areas, a -> a, 1100, 1000, n -> true));
        // Doesn't fit until two are
        assertEquals(2, Halves.count(areas, a -> a, 1100, 1000, n -> n >= 2));
        assertEquals(4, Halves.count(areas, a -> a, 1100, 1000, n -> false));
        assertEquals(4, Halves.count(areas, a -> a, 1100, 10, n -> true));
    }
}
