package com.sneakyav.client.relief.sheet;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ShelvesTest {

    @Test
    void nothingOverlapsOrSticksOut() {
        Random random = new Random(1);
        for (int round = 0; round < 20; round++) {
            int width = 512, height = 256;
            boolean[] taken = new boolean[width * height];
            Shelves shelves = new Shelves(width, height);
            int refused = 0;
            for (int i = 0; i < 400; i++) {
                int w = 1 + random.nextInt(random.nextInt(8) == 0 ? 130 : 34), h = 1 + random.nextInt(random.nextInt(8) == 0 ? 130 : 34);
                boolean fits = shelves.fits(w, h);
                Shelves.Place place = shelves.put(w, h);
                assertEquals(fits, place != null);
                if (place == null) {
                    refused++;
                    continue;
                }
                assertTrue(place.x() >= 0 && place.y() >= 0 && place.x() + w <= width && place.y() + h <= height);
                for (int y = place.y(); y < place.y() + h; y++) for (int x = place.x(); x < place.x() + w; x++) {
                    assertFalse(taken[y * width + x]);
                    taken[y * width + x] = true;
                }
            }
            assertTrue(refused > 0, "never full");
        }
    }

    @Test
    void picturesOfOneSizeFillTheSheet() {
        Shelves shelves = new Shelves(2048, 2048);
        shelves.put(1, 1);
        int count = 0;
        while (shelves.put(66, 66) != null) count++;
        assertTrue(count * 66L * 66 > 0.88 * 2048 * 2048, count + " fit");
    }

    @Test
    void whatIsLargerThanTheSheetDoesNotFit() {
        Shelves shelves = new Shelves(100, 50);
        assertNull(shelves.put(101, 10));
        assertNull(shelves.put(10, 51));
        assertNotNull(shelves.put(100, 50));
        assertNull(shelves.put(1, 1));
    }
}
