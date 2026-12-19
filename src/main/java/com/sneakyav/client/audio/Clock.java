package com.sneakyav.client.audio;

/** Offset from our System.nanoTime() to the server's, from the lowest-RTT of the last 10 PING/PONG samples. */
public final class Clock {

    private static final int WINDOW = 10;

    private final long[] rtts = new long[WINDOW];
    private final long[] offsets = new long[WINDOW];
    private int count;
    private int next;
    private volatile long offset;
    private volatile boolean synced;
    private volatile long rtt = -1;

    /** A PONG that arrived at {@code now} (our {@link System#nanoTime()}). */
    public synchronized void onPong(long clientNanos, long serverNanos, long now) {
        long rtt = now - clientNanos;
        if (rtt < 0) return;
        rtts[next] = rtt;
        offsets[next] = serverNanos - (clientNanos + now) / 2;
        next = (next + 1) % WINDOW;
        count = Math.min(count + 1, WINDOW);
        int best = 0;
        for (int i = 1; i < count; i++) {
            if (rtts[i] < rtts[best]) best = i;
        }
        offset = offsets[best];
        this.rtt = rtts[best];
        synced = true;
    }

    public synchronized void reset() {
        count = 0;
        next = 0;
        offset = 0;
        rtt = -1;
        synced = false;
    }

    /** The shortest of the last few round trips in milliseconds, or -1 before the first. */
    public int pingMillis() {
        return rtt < 0 ? -1 : (int) Math.min(Integer.MAX_VALUE, (rtt + 500_000) / 1_000_000);
    }

    public boolean isSynced() {
        return synced;
    }

    /** Server time minus ours, from the best sample so far. */
    public long offset() {
        return offset;
    }

    /** Current server System.nanoTime(). */
    public long serverNow() {
        return System.nanoTime() + offset;
    }
}
