package com.sneakyav.client.video.media;

import java.util.function.LongSupplier;

/**
 * At most {@code perSecond} units (bytes, or requests) for everyone together: a token bucket that starts empty and holds
 * at most one second's worth, so over any span t seconds long at most (t + 1) x perSecond go through. A caller that takes
 * more than is left waits until it has been earned. Thread-safe.
 */
final class RateCap {
    private final long rate;
    private final LongSupplier nanos;
    private double tokens;
    private long at;

    RateCap(long perSecond, LongSupplier nanos) {
        if (perSecond <= 0) throw new IllegalArgumentException("rate");
        this.rate = perSecond;
        this.nanos = nanos;
        this.tokens = 0;
        this.at = nanos.getAsLong();
    }

    /** Takes {@code bytes}, first waiting if they haven't been earned yet. */
    void take(long bytes) throws InterruptedException {
        long waitNanos = reserve(bytes);
        try {
            if (Thread.interrupted()) throw new InterruptedException(); // like sleep(0) would, without a wait
            if (waitNanos > 0) Thread.sleep(waitNanos / 1_000_000, (int) (waitNanos % 1_000_000));
        } catch (InterruptedException e) {
            giveBack(bytes); // never sent: later callers don't wait for them
            throw e;
        }
    }

    /** Bytes reserved but not used. Callers already asleep keep the wait they were given (conservative: never faster). */
    synchronized void giveBack(long bytes) {
        tokens = Math.min(rate, tokens + bytes);
    }

    /** Takes {@code bytes} (the balance may go negative) and says how long to wait before using them. */
    synchronized long reserve(long bytes) {
        long now = nanos.getAsLong();
        tokens = Math.min(rate, tokens + (now - at) * (double) rate / 1e9);
        at = now;
        tokens -= bytes;
        return tokens >= 0 ? 0 : (long) (-tokens * 1e9 / rate);
    }
}
