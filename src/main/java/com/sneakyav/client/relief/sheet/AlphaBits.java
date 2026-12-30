package com.sneakyav.client.relief.sheet;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Transparency;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;
import java.util.BitSet;

/**
 * Which pixels of a picture are clear and which half see-through: all that Minecraft asks a picture while it makes the
 * models, in a thirtieth of its memory.
 */
public final class AlphaBits {
    private final int width, height;
    /** Null if there are none. */
    private final BitSet clear, partly;

    public static AlphaBits of(NativeImage image) {
        int pixels = image.getWidth() * image.getHeight();
        return new AlphaBits(MemoryUtil.memIntBuffer(image.getPointer(), pixels), image.getWidth(), image.getHeight());
    }

    AlphaBits(IntBuffer pixels, int width, int height) {
        this.width = width;
        this.height = height;
        BitSet clear = new BitSet(), partly = new BitSet();
        for (int i = 0; i < width * height; i++) {
            int alpha = pixels.get(i) >>> 24;
            if (alpha == 0) clear.set(i);
            else if (alpha != 255) partly.set(i);
        }
        this.clear = kept(clear);
        this.partly = kept(partly);
    }

    private static BitSet kept(BitSet bits) {
        return bits.isEmpty() ? null : (BitSet) bits.clone(); // a copy is only as long as it has to be
    }

    public boolean clear(int x, int y) {
        if (x < 0 || y < 0 || x >= width || y >= height) throw new IllegalArgumentException("(" + x + ", " + y + ") outside of " + width + "x" + height);
        return clear != null && clear.get(y * width + x);
    }

    /** As {@link NativeImage#computeTransparency(int, int, int, int)}. */
    public Transparency transparency(int x0, int y0, int x1, int y1) {
        if (x0 < 0 || y0 < 0 || x1 > width || y1 > height) {
            throw new IllegalArgumentException("[" + x0 + ", " + y0 + ", " + x1 + ", " + y1 + "] outside of " + width + "x" + height);
        }
        return Transparency.of(any(clear, x0, y0, x1, y1), any(partly, x0, y0, x1, y1));
    }

    private boolean any(BitSet bits, int x0, int y0, int x1, int y1) {
        if (bits == null || x1 <= x0) return false;
        for (int y = y0; y < y1; y++) {
            int next = bits.nextSetBit(y * width + x0);
            if (next < 0) return false;
            if (next < y * width + x1) return true;
        }
        return false;
    }
}
