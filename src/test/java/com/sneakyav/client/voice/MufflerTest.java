package com.sneakyav.client.voice;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MufflerTest {
    /** How loud a tone is behind {@code walls}, in dB against as it was. */
    private static double db(double hz, float walls) {
        Muffler m = new Muffler();
        double in = 0, out = 0;
        for (int f = 0, n = 0; f < 50; f++) {
            short[] pcm = new short[960];
            for (int i = 0; i < pcm.length; i++, n++) pcm[i] = (short) (10_000 * Math.sin(2 * Math.PI * hz * n / 48_000));
            short[] was = pcm.clone();
            m.apply(pcm, walls);
            if (f < 10) continue;
            for (int i = 0; i < pcm.length; i++) {
                in += was[i] * was[i];
                out += pcm[i] * pcm[i];
            }
        }
        return 10 * Math.log10(out / in);
    }

    @Test
    void wallsTakeTheHighSoundsMost() {
        assertEquals(0, db(3000, 0), 1e-9);
        assertEquals(-2.5, db(200, 1), 0.5);
        assertTrue(db(3000, 1) < -20, "s and t are gone: " + db(3000, 1));
        assertTrue(db(1000, 0.2f) > -2, "beside a doorway it is clear: " + db(1000, 0.2f));
        assertTrue(db(200, 2) > -7, "still heard through a mountain: " + db(200, 2));
        assertTrue(db(1000, 2) < db(1000, 1));
    }

    @Test
    void itGoesThereWithoutAJump() {
        Muffler m = new Muffler();
        int most = 0, last = 0;
        double before = 2 * Math.PI * 300 / 48_000 * 10_000;
        for (int f = 0, n = 0; f < 100; f++) {
            short[] pcm = new short[960];
            for (int i = 0; i < pcm.length; i++, n++) pcm[i] = (short) (10_000 * Math.sin(2 * Math.PI * 300 * n / 48_000));
            m.apply(pcm, f / 10 % 2 == 0 ? 0 : 2);
            for (short s : pcm) {
                most = Math.max(most, Math.abs(s - last));
                last = s;
            }
        }
        assertTrue(most < before * 1.3, "a step of " + most + ", the tone itself has " + before);
    }
}
