package com.sneakyav.client.voice;

/** Makes a voice sound as from behind walls: a low-pass that closes, and a little less volume, both without a jump. */
final class Muffler {
    /** Heard through {@link Acoustics#MOST} walls there is no less left than this. */
    private static final double OPEN_HZ = 18_000, ONE_WALL_HZ = 800, CLOSED_HZ = 450, ONE_WALL_GAIN = 0.75, RATE = 48_000;
    /** How far it goes to where it should be in each step, and samples in one: about 100 ms for most of the way. */
    private static final double PART = 0.03;
    private static final int STEP = 120;

    private double walls = -1, a, b;

    /** Changes {@code pcm} to how it sounds through {@code target} walls, 0 = not at all. */
    void apply(short[] pcm, float target) {
        if (walls < 0) walls = target; // the first of it: from where it is
        if (target == 0 && walls < 0.01) {
            walls = a = b = 0;
            return;
        }
        for (int from = 0; from < pcm.length; from += STEP) {
            walls += (target - walls) * PART;
            // a state variable filter: it can be moved while it runs
            double g = Math.tan(Math.PI * hz(walls) / RATE), k = Math.sqrt(2), d = 1 / (1 + g * (g + k)), gain = gain(walls);
            for (int i = from; i < Math.min(from + STEP, pcm.length); i++) {
                double high = pcm[i] - b, band = d * (a + g * high), low = b + g * band;
                a = 2 * band - a;
                b = 2 * low - b;
                pcm[i] = (short) Math.clamp(Math.round(low * gain), Short.MIN_VALUE, Short.MAX_VALUE);
            }
        }
    }

    /** What comes next has nothing to do with what came before. */
    void reset() {
        walls = -1;
        a = b = 0;
    }

    private static double hz(double walls) {
        return walls <= 1 ? OPEN_HZ * Math.pow(ONE_WALL_HZ / OPEN_HZ, walls)
                : ONE_WALL_HZ * Math.pow(CLOSED_HZ / ONE_WALL_HZ, (walls - 1) / (Acoustics.MOST - 1));
    }

    private static double gain(double walls) {
        return Math.pow(ONE_WALL_GAIN, walls);
    }
}
