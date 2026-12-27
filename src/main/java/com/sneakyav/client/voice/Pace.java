package com.sneakyav.client.voice;

/** Allows {@code burst} at once and one more every {@code nanos}. One thread. */
final class Pace {
    private final int burst;
    private final long nanos;
    private double left;
    private long at;
    private boolean started;

    Pace(int burst, long nanos) {
        this.burst = burst;
        this.nanos = nanos;
        left = burst;
    }

    boolean allow(long now) {
        if (started) left = Math.min(burst, left + (now - at) / (double) nanos);
        started = true;
        at = now;
        if (left < 1) return false;
        left--;
        return true;
    }
}
