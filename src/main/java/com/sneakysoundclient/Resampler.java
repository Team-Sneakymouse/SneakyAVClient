package com.sneakysoundclient;

/**
 * Band-limited resampling with a Kaiser-windowed sinc, the same filter SneakySendSound uses: songs at 44.1 kHz keep
 * clean treble instead of the grit straight-line interpolation leaves. Runs once per file as it loads.
 */
final class Resampler {
    private static final double PASS = 0.91;
    private static final int ZERO_CROSSINGS = 32;
    private static final double BETA = 8.0;
    private static final int MAX_PHASES = 4096;

    private final int inRate;
    private final int outRate;
    private final long up;
    private final long down;
    private final double cutoff;
    private final int half;
    private final int phases;
    /** Higher rates would make the filter table (and the output) too big to hold. */
    static final int MAX_RATE = 384_000;
    private final boolean exact;
    private final float[][] table;

    Resampler(int inRate, int outRate) {
        if (inRate <= 0 || outRate <= 0 || inRate > MAX_RATE || outRate > MAX_RATE) {
            throw new IllegalArgumentException("sample rates must be 1 to " + MAX_RATE);
        }
        this.inRate = inRate;
        this.outRate = outRate;
        int divisor = gcd(inRate, outRate);
        up = outRate / divisor;
        down = inRate / divisor;
        cutoff = PASS * Math.min(1.0, (double) outRate / inRate);
        half = (int) Math.ceil(ZERO_CROSSINGS / cutoff);
        phases = up <= MAX_PHASES ? (int) up : MAX_PHASES;
        exact = phases == up;
        table = new float[phases + 1][];
        for (int p = 0; p <= phases; p++) table[p] = row((double) p / phases);
    }

    private float[] row(double fraction) {
        double[] weights = new double[2 * half];
        double sum = 0;
        for (int j = 0; j < weights.length; j++) {
            double distance = (j - half + 1) - fraction;
            weights[j] = cutoff * sinc(cutoff * distance) * kaiser(distance / half);
            sum += weights[j];
        }
        float[] row = new float[weights.length];
        for (int j = 0; j < row.length; j++) row[j] = (float) (weights[j] / sum);
        return row;
    }

    float[] process(float[] input) {
        if (inRate == outRate) return input;
        int length = (int) ((long) input.length * outRate / inRate);
        float[] output = new float[length];
        for (int i = 0; i < length; i++) {
            long position = i * down;
            int base = (int) (position / up);
            long remainder = position % up;
            if (exact) {
                output[i] = (float) dot(input, base, table[(int) remainder]);
            } else {
                double at = (double) remainder / up * phases;
                int p = (int) Math.floor(at);
                double blend = at - p;
                output[i] = (float) (dot(input, base, table[p]) * (1 - blend) + dot(input, base, table[p + 1]) * blend);
            }
        }
        return output;
    }

    private double dot(float[] input, int base, float[] weights) {
        int first = base - half + 1;
        double sum = 0;
        for (int j = 0; j < weights.length; j++) {
            int at = first + j;
            if (at >= 0 && at < input.length) sum += input[at] * weights[j];
        }
        return sum;
    }

    private static double sinc(double x) {
        return Math.abs(x) < 1e-12 ? 1.0 : Math.sin(Math.PI * x) / (Math.PI * x);
    }

    private static double kaiser(double x) {
        return Math.abs(x) >= 1 ? 0.0 : bessel0(BETA * Math.sqrt(1 - x * x)) / bessel0(BETA);
    }

    private static double bessel0(double x) {
        double sum = 1, term = 1;
        for (int k = 1; term > 1e-12 * sum; k++) {
            double step = x / (2 * k);
            term *= step * step;
            sum += term;
        }
        return sum;
    }

    private static int gcd(int a, int b) {
        return b == 0 ? a : gcd(b, a % b);
    }
}
