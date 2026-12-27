package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;

/**
 * When each frame of a feed is due, on the server's clock. Every viewer computes the same frame for the same moment,
 * so all screens of a feed agree (within clock error) and a late joiner lands on the current frame.
 *
 * <p>Frame {@code f} is due at {@code start + f / fps}. Segment {@code s} holds frames {@code s * segFrames} up to
 * the next segment. A looping feed of {@code n} segments plays file {@code s % n} as segment {@code s}.
 */
public record Schedule(long startServerNanos, int fpsNum, int fpsDen, int segFrames, int segments, boolean loop, boolean live) {
    private static final long NANOS = 1_000_000_000L;

    public Schedule {
        if (fpsNum <= 0 || fpsDen <= 0 || segFrames <= 0 || segments < 0) throw new IllegalArgumentException("bad schedule");
    }

    public static Schedule of(VideoMessage.Manifest m, long startServerNanos) {
        return new Schedule(startServerNanos, m.fpsNum(), m.fpsDen(), m.segFrames(), m.segments(), m.loop(), m.live());
    }

    public double fps() {
        return (double) fpsNum / fpsDen;
    }

    /** The frame due at {@code serverNanos}: negative before the start. */
    public long frameAt(long serverNanos) {
        // split so days of uptime can't overflow: delta = a * B + b, frames = a * num + floor(b * num / B)
        long b = fpsDen * NANOS, delta = serverNanos - startServerNanos;
        return Math.floorDiv(delta, b) * fpsNum + Math.floorDiv(Math.floorMod(delta, b) * fpsNum, b);
    }

    /** Server time at which {@code frame} is due: the first nanosecond at which {@link #frameAt} gives it. */
    public long dueNanos(long frame) {
        long q = Math.floorDiv(frame, fpsNum), r = Math.floorMod(frame, fpsNum);
        return startServerNanos + q * fpsDen * NANOS + Math.ceilDiv(r * fpsDen * NANOS, fpsNum);
    }

    public long segmentOf(long frame) {
        return Math.floorDiv(frame, segFrames);
    }

    public long firstFrame(long segment) {
        return segment * segFrames;
    }

    /** The file that holds segment {@code segment}. */
    public long fileIndex(long segment) {
        return loop && segments > 0 ? Math.floorMod(segment, (long) segments) : segment;
    }

    /** True past the last segment of a feed that neither loops nor is live: nothing more to fetch. */
    public boolean ended(long segment) {
        return !live && !loop && segments > 0 && segment >= segments;
    }
}
