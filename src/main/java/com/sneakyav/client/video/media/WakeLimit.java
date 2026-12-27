package com.sneakyav.client.video.media;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How often a screen may build its GPU side and player (each PLAY, SCREEN change or wake does): {@code burst} at once,
 * then one per {@code everyNanos}, per screen id, and four times that for all screens together (so new or forgotten
 * ids don't buy more). A server that keeps redefining or restarting screens gets them rebuilt at that pace, not every
 * message. Remembers the last 64 screens. Render thread only.
 */
public final class WakeLimit {
    private final int burst;
    private final long everyNanos;
    private final Map<Integer, double[]> buckets = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, double[]> eldest) {
            return size() > 64;
        }
    };

    private final double[] all;

    public WakeLimit(int burst, long everyNanos) {
        this.burst = burst;
        this.everyNanos = everyNanos;
        this.all = new double[]{4.0 * burst, Long.MIN_VALUE};
    }

    /** True (and counted) if screen {@code id} may build now. */
    public boolean allow(int id, long nowNanos) {
        double[] b = buckets.computeIfAbsent(id, k -> new double[]{burst, nowNanos}); // {tokens, last refill}
        refill(b, burst, everyNanos, nowNanos);
        refill(all, 4.0 * burst, everyNanos / 4, nowNanos);
        if (b[0] < 1 || all[0] < 1) return false;
        b[0]--;
        all[0]--;
        return true;
    }

    /** A build that was allowed but failed before it made anything: its count goes back. */
    public void refund(int id) {
        double[] b = buckets.get(id);
        if (b != null) b[0] = Math.min(burst, b[0] + 1);
        all[0] = Math.min(4.0 * burst, all[0] + 1);
    }

    private static void refill(double[] b, double max, long every, long now) {
        if (b[1] != Long.MIN_VALUE) b[0] = Math.min(max, b[0] + (now - b[1]) / (double) every);
        b[1] = now;
    }
}
