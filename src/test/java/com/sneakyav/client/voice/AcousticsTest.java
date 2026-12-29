package com.sneakyav.client.voice;

import com.sneakyav.client.audio.Speaker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AcousticsTest {
    private interface Solid {
        boolean at(int x, int y, int z);
    }

    private static Acoustics world(double soaks, Solid solid) {
        return new Acoustics(new Acoustics.World() {
            public double wall(int x, int y, int z, double[] from, double[] to, double length) {
                return solid.at(x, y, z) ? length : 0;
            }

            public double soaks(int x, int y, int z, double[] from, double[] to) {
                return solid.at(x, y, z) ? soaks : -1;
            }
        });
    }

    private static double[] at(double x, double y, double z) {
        return new double[]{x, y, z};
    }

    /** Inside from -w to w across and h high, with walls all around. */
    private static Speaker.Room room(double soaks, int w, int h) {
        Acoustics a = world(soaks, (x, y, z) -> Math.abs(x) > w || Math.abs(z) > w || y < 0 || y >= h);
        a.feel(at(0.5, 1.6, 0.5), Acoustics.RAYS);
        return a.room();
    }

    @Test
    void wallsCount() {
        double[] ear = at(0.5, 1.6, 0.5);
        assertEquals(0, world(0, (x, y, z) -> false).walls(ear, at(20.3, 2, -7)));
        assertEquals(1, world(0, (x, y, z) -> x == 5).walls(ear, at(10.5, 1.6, 0.5)), 1e-4, "one wall without an end");
        assertEquals(1, world(0, (x, y, z) -> x == -5).walls(ear, at(-10.5, 1.6, 0.5)), 1e-4, "the other way");
        assertEquals(1, world(0, (x, y, z) -> y == 5).walls(ear, at(0.5, 9.6, 0.5)), 1e-4, "a ceiling");
        assertEquals(Acoustics.MOST, world(0, (x, y, z) -> x > 2 && x < 9).walls(ear, at(12.5, 1.6, 0.5)), 1e-4, "a mountain");
        assertEquals(0, world(0, (x, y, z) -> x == 10 || x == 0 && y == 1).walls(ear, at(10.5, 1.6, 0.5)), "a radio in a wall, an ear in a slab");
    }

    @Test
    void soundComesThroughADoorway() {
        // a wall with a doorway of one block at z = 0
        Acoustics a = world(0, (x, y, z) -> x == 5 && !(z == 0 && y >= 0 && y < 3));
        assertEquals(0, a.walls(at(0.5, 1.6, 0.5), at(10.5, 1.6, 0.5)));
        float beside = a.walls(at(0.5, 1.6, 1.6), at(10.5, 1.6, 1.6)), farther = a.walls(at(0.5, 1.6, 3.1), at(10.5, 1.6, 3.1));
        assertTrue(beside > 0 && beside < 0.3, "beside it " + beside);
        assertTrue(farther > beside && farther < 0.6, "farther " + farther);
        for (double z = -2.9; z < 3.9; z += 0.2) {
            float w = a.walls(at(0.5, 1.6, z), at(10.5, 1.6, z));
            assertTrue(w <= 0.4, "from " + z + " it is " + w);
        }
        assertEquals(1, a.walls(at(0.5, 1.6, 9.5), at(10.5, 1.6, 9.5)), 1e-4, "far from it");
    }

    @Test
    void standingAtAWallIsntHearingThroughIt() {
        // the ear right at the wall: the ways round must not begin on its other side
        assertEquals(1, world(0, (x, y, z) -> x == 1).walls(at(0.8, 1.6, 0.5), at(2.2, 1.6, 0.5)), 1e-4);
        assertEquals(1, world(0, (x, y, z) -> z == 1).walls(at(0.5, 1.6, 0.9), at(0.5, 1.6, 8.5)), 1e-4);
    }

    @Test
    void largeHardRoomsEchoAndOthersDont() {
        assertEquals(Speaker.Room.NONE, new Acoustics(null).room());
        Acoustics field = world(SoundBlocks.HARD, (x, y, z) -> y < 0);
        field.feel(at(0.5, 1.6, 0.5), Acoustics.RAYS);
        assertEquals(Speaker.Room.NONE, field.room(), "a field");
        assertEquals(Speaker.Room.NONE, room(SoundBlocks.WOOD, 2, 3), "a wooden room");
        assertEquals(Speaker.Room.NONE, room(SoundBlocks.SOFT, 10, 8), "a hall full of carpets");
        Speaker.Room cellar = room(SoundBlocks.HARD, 4, 4), cathedral = room(SoundBlocks.HARD, 14, 20);
        System.out.println("cellar " + cellar + ", cathedral " + cathedral);
        assertTrue(cellar.level() > 0 && cellar.level() < cathedral.level(), cellar + " " + cathedral);
        assertTrue(cathedral.seconds() > 2 && cathedral.seconds() <= 3, "" + cathedral);
    }

    @Test
    void aCrowdIsLookedAtInTurns() {
        java.util.Set<Integer> ids = new java.util.HashSet<>();
        for (int i = 0; i < 96; i++) ids.add(i * 4);
        java.util.Map<Integer, Integer> looked = new java.util.HashMap<>();
        for (int tick = 1; tick <= 24; tick++) {
            var due = SoundSurroundings.due(ids, looked, tick);
            assertEquals(8, due.size());
            for (int id : due) assertNull(tick <= 12 ? looked.put(id, tick) : null, "again before all had a turn");
            if (tick == 12) assertEquals(ids, looked.keySet());
            if (tick > 12) for (int id : due) assertEquals(tick - 12, looked.put(id, tick), "the longest wait first");
        }
        ids.add(1);
        assertEquals(1, SoundSurroundings.due(ids, looked, 25).getFirst(), "a new one at once");
        assertEquals(java.util.List.of(), SoundSurroundings.due(java.util.Set.of(1), java.util.Map.of(1, 25), 28), "not every tick");
    }

    @Test
    void itIsCheap() {
        Acoustics a = world(0.08, (x, y, z) -> (x & 15) == 5);
        long start = System.nanoTime();
        int n = 3000;
        for (int i = 0; i < n; i++) a.walls(at(0.5, 1.6, 0.5), at(40.5, 9.6, 20.5 + i % 7));
        double micros = (System.nanoTime() - start) / 1000.0 / n;
        System.out.println("walls: " + micros + " us each");
        assertTrue(micros < 500, micros + " us");
    }
}
