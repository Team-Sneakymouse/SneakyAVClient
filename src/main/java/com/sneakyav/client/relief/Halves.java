package com.sneakyav.client.relief;

import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/** Which pictures to make half as wide and half as high, and how. Knows nothing of Minecraft. */
final class Halves {
    /** How full a sheet can get, and how much emptier each further try is. */
    private static final double FULLEST = 1, STEP = 0.025;

    private Halves() {
    }

    /**
     * Halves as few of {@code candidates} as it takes, from the first on, and none twice.
     *
     * @param area  what one takes on the sheet, in pixels
     * @param total what they all take, with those that aren't candidates
     * @param sheet the pixels the sheet may have
     * @param fits  whether everything fits when the first so many are halved
     * @return how many to halve; all of them if even that isn't enough
     */
    static <T> int count(List<T> candidates, ToLongFunction<T> area, long total, long sheet, Predicate<Integer> fits) {
        int count = 0;
        for (double full = FULLEST; ; full -= STEP) {
            while (count < candidates.size() && total > full * sheet) total -= area.applyAsLong(candidates.get(count++)) * 3 / 4;
            if (count == candidates.size() || fits.test(count)) return count;
        }
    }

    /** The largest power of two that divides both. */
    static int even(int width, int height) {
        return Integer.lowestOneBit(width | height);
    }

    /** A patch is this many pixels of the half picture wide and high. */
    private static final int PATCH = 8;
    /** Four pixels this far apart, on average and in their most different color, become one that looks like none of them. */
    private static final int LOST = 60;

    /**
     * How bad the half picture looks where it looks worst: 0 is fine, 64 is all lost. A small label counts as much on a large
     * picture as on a small one, so letters a pixel thick score high and large lettering low. The very worst patches of
     * a larger picture are let pass: a few sparkles aren't letters.
     */
    static int damage(IntBuffer from, int width, int height) {
        int across = (width / 2 + PATCH - 1) / PATCH, down = (height / 2 + PATCH - 1) / PATCH;
        int[] patches = new int[across * down];
        for (int y = 0; y < height; y += 2) {
            for (int x = 0; x < width; x += 2) {
                int at = y * width + x;
                if (lost(from.get(at), from.get(at + 1), from.get(at + width), from.get(at + width + 1))) patches[y / 2 / PATCH * across + x / 2 / PATCH]++;
            }
        }
        Arrays.sort(patches);
        return patches[patches.length - 1 - Math.min(3, patches.length / 16)];
    }

    private static boolean lost(int a, int b, int c, int d) {
        if (a == b && c == d && a == c) return false;
        for (int shift = 0; shift < 32; shift += 8) {
            int inA = seen(a, shift), inB = seen(b, shift), inC = seen(c, shift), inD = seen(d, shift), sum = inA + inB + inC + inD;
            // the average distance to the average, times 16
            if (Math.abs(4 * inA - sum) + Math.abs(4 * inB - sum) + Math.abs(4 * inC - sum) + Math.abs(4 * inD - sum) > 16 * LOST) return true;
        }
        return false;
    }

    /** A color as far as it's opaque, or how opaque it is. */
    private static int seen(int pixel, int shift) {
        int value = pixel >>> shift & 255;
        return shift == 24 ? value : value * (pixel >>> 24) / 255;
    }

    /** Red, green, blue and alpha, a byte each with alpha highest. Both sizes of {@code from} are even. */
    static void halve(IntBuffer from, int width, int height, IntBuffer to) {
        for (int y = 0, out = 0; y < height; y += 2) {
            int row = y * width;
            for (int x = row; x < row + width; x += 2, out++) {
                to.put(out, pixel(from.get(x), from.get(x + 1), from.get(x + width), from.get(x + width + 1)));
            }
        }
    }

    /**
     * Colors count by how opaque they are, so see-through pixels don't darken an edge. Four pixels that are each opaque
     * or see-through give one that is too: half see-through ones would be drawn another way, and slower.
     */
    static int pixel(int a, int b, int c, int d) {
        if (a == b && c == d && a == c) return a;
        int alphaA = a >>> 24, alphaB = b >>> 24, alphaC = c >>> 24, alphaD = d >>> 24;
        int sum = alphaA + alphaB + alphaC + alphaD;
        int alpha = (sum + 2) / 4;
        if (hard(alphaA) && hard(alphaB) && hard(alphaC) && hard(alphaD)) alpha = sum >= 2 * 255 ? 255 : 0;
        if (alpha == 0) return 0;
        int pixel = alpha << 24;
        for (int shift = 0; shift < 24; shift += 8) {
            int color = (a >>> shift & 255) * alphaA + (b >>> shift & 255) * alphaB + (c >>> shift & 255) * alphaC + (d >>> shift & 255) * alphaD;
            pixel |= (color + sum / 2) / sum << shift;
        }
        return pixel;
    }

    private static boolean hard(int alpha) {
        return alpha == 0 || alpha == 255;
    }
}
