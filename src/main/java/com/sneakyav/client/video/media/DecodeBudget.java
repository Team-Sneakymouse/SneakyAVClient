package com.sneakyav.client.video.media;

/**
 * Decoded frames per second, as a token bucket: {@code burst} frames at once, then {@code perSecond}. Each screen's
 * player has one (1.5 times its frame rate, catch-up included), and all players share {@link #ALL}. A player waits
 * for both before it feeds a unit to its decoder, so what a server's stream can make this client decode is bounded
 * per screen and in total. Thread-safe.
 */
public final class DecodeBudget {
    /** Decoded frames per second of every screen together ({@code -Dsneakyav.decodeFps}, default 600). */
    public static final DecodeBudget ALL = new DecodeBudget(Math.max(30, Integer.getInteger("sneakyav.decodeFps", 600)), 60);

    /** A screen decodes at most this many times its frame rate. */
    public static final double PER_SCREEN_FACTOR = 1.5;

    private final double perSecond, burst;
    private double tokens;
    /** Time credited up to; only ever moves forward (an older timestamp from another thread credits nothing). */
    private long at;
    private boolean started;

    public DecodeBudget(double perSecond, double burst) {
        if (perSecond <= 0 || burst < 1) throw new IllegalArgumentException("rate and burst must be positive");
        this.perSecond = perSecond;
        this.burst = burst;
        this.tokens = burst;
    }

    /** One screen's: 1.5 times {@code fps}, a burst of half a second (at least a unit's most frames). */
    public static DecodeBudget forScreen(double fps) {
        return new DecodeBudget(PER_SCREEN_FACTOR * fps, Math.max(Bitstream.MAX_FRAMES, fps / 2));
    }

    /** Takes {@code frames} if the budget has them at {@code now} (nanos) and returns 0; else how long to wait (nanos). */
    public synchronized long take(int frames, long now) {
        if (!started) { // starts full, credited from its first use
            started = true;
            at = now;
        } else if (now - at > 0) {
            tokens = Math.min(burst, tokens + (now - at) * perSecond / 1e9);
            at = now;
        }
        if (tokens >= frames) {
            tokens -= frames;
            return 0;
        }
        return Math.max(1, (long) Math.ceil((frames - tokens) / perSecond * 1e9));
    }
}
