package com.sneakyav.client.core;

/**
 * The server's clock as seen from here, from PING/PONG pairs: of the last {@link #WINDOW} samples, the one with the
 * lowest round trip wins; offset = server - (send + rtt / 2). The error is bounded by how uneven the two directions
 * are (a few ms). A window rather than the best sample ever, so clock drift between the two machines can't build up.
 * Shared by every module (video now, audio later): all of them schedule against this clock.
 */
public final class ClockSync {
    public static final int WINDOW = 16;

    private final long[] rtts = new long[WINDOW], offsets = new long[WINDOW];
    private int samples;
    private volatile long offset;
    private volatile long rtt = Long.MAX_VALUE;
    private volatile boolean synced;

    /** @param receivedNanos local time the PONG arrived, stamped on the network thread */
    public synchronized void sample(long sentNanos, long serverNanos, long receivedNanos) {
        long r = receivedNanos - sentNanos;
        if (r < 0) return;
        int i = samples++ % WINDOW;
        rtts[i] = r;
        offsets[i] = serverNanos - (sentNanos + r / 2);
        int best = 0, n = Math.min(samples, WINDOW);
        for (int k = 1; k < n; k++) if (rtts[k] < rtts[best]) best = k;
        offset = offsets[best];
        rtt = rtts[best];
        synced = true;
    }

    /** Estimated server clock now (the server's System.nanoTime domain). */
    public long serverNow() {
        return System.nanoTime() + offset;
    }

    public long offsetNanos() {
        return offset;
    }

    public boolean synced() {
        return synced;
    }

    public long bestRttNanos() {
        return rtt;
    }

    public synchronized void reset() {
        samples = 0;
        synced = false;
        offset = 0;
        rtt = Long.MAX_VALUE;
    }
}
