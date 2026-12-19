package com.sneakyav.client.audio;

/**
 * Band-limited resampling with a Kaiser-windowed sinc, the same filter SneakySendSound uses: songs at 44.1 kHz keep
 * clean treble instead of the grit straight-line interpolation leaves. Streams: input goes in in blocks
 * ({@link #push}), each output sample comes out as soon as the input it needs is in, and only that much input is
 * kept; {@link #finish} gives the rest, reading past the end as silence.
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

    /** Takes output samples, one at a time. */
    interface Out {
        void put(float sample) throws java.io.IOException;
    }

    /** Input samples kept: from {@link #bufStart}, {@link #bufLength} of them. */
    private float[] buf = new float[8192];
    private long bufStart;
    private int bufLength;
    private long inCount;
    private long outCount;

    Resampler(int inRate, int outRate) {
        this(inRate, outRate, () -> { });
    }

    /** {@code check} is called as its tables are made, which takes a moment for odd rates: it can throw to stop that. */
    Resampler(int inRate, int outRate, Runnable check) {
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
        for (int p = 0; p <= phases; p++) {
            check.run();
            table[p] = row((double) p / phases);
        }
    }

    /** About what one takes, in bytes, nearly all of it tables: 3 MB for an odd rate. */
    static long bytes(int inRate, int outRate) {
        long up = outRate / gcd(inRate, outRate);
        long half = (long) Math.ceil(ZERO_CROSSINGS / (PASS * Math.min(1.0, (double) outRate / inRate)));
        return (Math.min(up, MAX_PHASES) + 1) * (2 * half * Float.BYTES + 24) + 32_768;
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

    /** Adds {@code length} input samples and puts out every output sample they complete. */
    void push(float[] input, int length, Out out) throws java.io.IOException {
        if (bufLength + length > buf.length) buf = java.util.Arrays.copyOf(buf, Math.max(buf.length * 2, bufLength + length));
        System.arraycopy(input, 0, buf, bufLength, length);
        bufLength += length;
        inCount += length;
        emit(out, false);
    }

    /** The input has ended: puts out the rest, as many samples as the input's length at the output rate. */
    void finish(Out out) throws java.io.IOException {
        emit(out, true);
    }

    private void emit(Out out, boolean finishing) throws java.io.IOException {
        long total = finishing ? inCount * outRate / inRate : Long.MAX_VALUE;
        while (outCount < total) {
            long position = outCount * down;
            long base = position / up;
            if (!finishing && base + half > inCount - 1) break; // needs input not in yet
            long remainder = position % up;
            float value;
            if (exact) {
                value = (float) dot(base, table[(int) remainder]);
            } else {
                double at = (double) remainder / up * phases;
                int p = (int) Math.floor(at);
                double blend = at - p;
                value = (float) (dot(base, table[p]) * (1 - blend) + dot(base, table[p + 1]) * blend);
            }
            out.put(value);
            outCount++;
        }
        // keep only what the next output sample can still need
        long keepFrom = outCount * down / up - half + 1;
        int drop = (int) Math.max(0, Math.min(bufLength, keepFrom - bufStart));
        if (drop > 0) {
            System.arraycopy(buf, drop, buf, 0, bufLength - drop);
            bufStart += drop;
            bufLength -= drop;
        }
    }

    private double dot(long base, float[] weights) {
        long first = base - half + 1;
        double sum = 0;
        for (int j = 0; j < weights.length; j++) {
            long at = first + j - bufStart;
            if (at >= 0 && at < bufLength) sum += buf[(int) at] * weights[j];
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
