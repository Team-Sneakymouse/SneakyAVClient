package com.sneakyav.client.voice;

/** Loudness in dB below the loudest a sample can be: 0 is the top, -90 as good as silent. */
final class Level {
    static final float SILENT = -90;

    private Level() { }

    /** Of the frame as a whole (RMS). */
    static float of(short[] frame) {
        double sum = 0;
        for (short s : frame) sum += (double) s * s;
        return db(Math.sqrt(sum / frame.length) / 32768);
    }

    /** Of its loudest sample. */
    static float peak(short[] frame) {
        int most = 0;
        for (short s : frame) most = Math.max(most, Math.abs((int) s));
        return db(most / 32768.0);
    }

    static float db(double part) {
        return part <= 0 ? SILENT : (float) Math.max(SILENT, 20 * Math.log10(part));
    }

    static float factor(float db) {
        return (float) Math.pow(10, db / 20);
    }
}
