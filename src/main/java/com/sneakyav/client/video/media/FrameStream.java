package com.sneakyav.client.video.media;

import java.io.Closeable;
import java.io.IOException;

/** Frames of one segment as they arrive. {@link #next()} returns null at the end of the segment. */
public interface FrameStream extends Closeable {
    /** One compressed frame (an AV1 temporal unit). {@code index} is its position inside the segment, from 0. */
    record Frame(int index, byte[] data) { }

    Frame next() throws IOException;

    /** The rendition the segment came in when the source gave another than was asked for (push does), else null. */
    default String rendition() {
        return null;
    }
}
