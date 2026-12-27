package com.sneakyav.client.video.media;

import java.io.IOException;

/** Where a player gets segment {@code index} of a rendition (one closed GOP in IVF). */
public interface SegmentSource extends AutoCloseable {
    /** {@code fileIndex} is the segment to fetch; for a looping feed it repeats while {@code index} keeps counting. */
    FrameStream open(String rendition, long index, long fileIndex) throws IOException;

    @Override
    default void close() { }

    /** The source is busy (HTTP 503): try again after {@code retryAfterMs}. Not a transport failure. */
    final class Busy extends IOException {
        public final long retryAfterMs;

        public Busy(long retryAfterMs) {
            super("origin busy, retry after " + retryAfterMs + " ms");
            this.retryAfterMs = retryAfterMs;
        }
    }

    /**
     * The segment won't come (whole): the server went on to a later one (push skips a segment that starts playing
     * before it is sent). Not a transport failure; the player joins again from the clock, after it.
     */
    final class Skipped extends IOException {
        /** The segment that won't come, and the latest one that is coming (the place to join again). */
        public final long index, resumeAt;

        public Skipped(long index, long resumeAt) {
            super("segment " + index + " skipped by the server (it sends " + resumeAt + ")");
            this.index = index;
            this.resumeAt = Math.max(index + 1, resumeAt);
        }
    }
}
