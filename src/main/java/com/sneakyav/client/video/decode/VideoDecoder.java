package com.sneakyav.client.video.decode;

import com.sneakyav.client.video.media.Picture;

/** A native video decoder. Not thread-safe: one thread at a time. */
public interface VideoDecoder extends AutoCloseable {
    interface Sink {
        void accept(Picture p);
    }

    /** Feeds one compressed frame (an AV1 temporal unit); decoded pictures go to {@code sink}, in display order. */
    void decode(byte[] data, Sink sink);

    /** Before a segment is fed: why its sequence header OBU (on its own) can't be decoded here, or null if it can. */
    default String admit(byte[] sequenceHeader) {
        return null;
    }

    /** Drops all state; call before feeding from a new keyframe after a seek. */
    void flush();

    String name();

    @Override
    void close();
}
