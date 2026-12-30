package com.sneakyav.client.relief.sheet;

import com.mojang.blaze3d.platform.Transparency;
import org.junit.jupiter.api.Test;

import java.nio.IntBuffer;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class AlphaBitsTest {

    @Test
    void saysWhatThePixelsSay() {
        Random random = new Random(2);
        for (int round = 0; round < 300; round++) {
            int width = 1 + random.nextInt(40), height = 1 + random.nextInt(40), kinds = 1 + random.nextInt(3);
            int[] pixels = new int[width * height];
            for (int i = 0; i < pixels.length; i++) {
                int alpha = random.nextInt(9) > 0 ? 255 : new int[] {255, 0, 1 + random.nextInt(254)}[random.nextInt(kinds)];
                pixels[i] = alpha << 24 | random.nextInt(1 << 24);
            }
            AlphaBits bits = new AlphaBits(IntBuffer.wrap(pixels), width, height);
            for (int i = 0; i < pixels.length; i++) assertEquals(pixels[i] >>> 24 == 0, bits.clear(i % width, i / width));
            for (int part = 0; part < 40; part++) {
                int x0 = random.nextInt(width + 1), y0 = random.nextInt(height + 1), x1 = random.nextInt(width + 1), y1 = random.nextInt(height + 1);
                boolean clear = false, partly = false;
                for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) {
                    int alpha = pixels[y * width + x] >>> 24;
                    clear |= alpha == 0;
                    partly |= alpha > 0 && alpha < 255;
                }
                assertEquals(Transparency.of(clear, partly), bits.transparency(x0, y0, x1, y1));
            }
        }
    }

    @Test
    void refusesWhatIsOutside() {
        AlphaBits bits = new AlphaBits(IntBuffer.wrap(new int[4]), 2, 2);
        assertThrows(IllegalArgumentException.class, () -> bits.clear(2, 0));
        assertThrows(IllegalArgumentException.class, () -> bits.transparency(0, 0, 3, 1));
        assertEquals(Transparency.of(true, false), bits.transparency(0, 0, 2, 2));
    }
}
