package com.sneakyav.client.video.media;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

/**
 * A decoded frame owned by the mod: Y, U and V copied out of the decoder with the decoder's strides kept, so the
 * render thread uploads each plane with one write into an R8 texture that is {@code stride} texels wide (the shader
 * scales u by width / stride). No repacking: three copies per frame. Pooled: the decode thread fills a free buffer,
 * the render thread uploads it and gives it back.
 */
public final class FrameBuffer implements AutoCloseable {
    private Arena arena;
    private MemorySegment y, u, v;
    public int width, height, strideY, strideUV;
    /** Frame number in the feed. */
    public long frame;

    /** True once a picture was copied in (a buffer is never handed out without one). */
    public boolean filled() {
        return arena != null && width > 0 && height > 0;
    }

    /** Native bytes held (for the memory budget). */
    public long bytes() {
        return arena == null ? 0 : y.byteSize() + u.byteSize() + v.byteSize();
    }

    public void copyFrom(Picture p) {
        int ch = p.chromaHeight();
        if (arena == null || p.strideY() != strideY || p.strideUV() != strideUV || p.height() != height) {
            close();
            arena = Arena.ofShared();
            y = arena.allocate((long) p.strideY() * p.height(), 64);
            u = arena.allocate((long) p.strideUV() * ch, 64);
            v = arena.allocate((long) p.strideUV() * ch, 64);
        }
        width = p.width();
        height = p.height();
        strideY = p.strideY();
        strideUV = p.strideUV();
        MemorySegment.copy(p.y(), 0, y, 0, y.byteSize());
        MemorySegment.copy(p.u(), 0, u, 0, u.byteSize());
        MemorySegment.copy(p.v(), 0, v, 0, v.byteSize());
    }

    public int chromaHeight() {
        return (height + 1) / 2;
    }

    public ByteBuffer y() { return y.asByteBuffer(); }
    public ByteBuffer u() { return u.asByteBuffer(); }
    public ByteBuffer v() { return v.asByteBuffer(); }

    /** Frees the native memory; the buffer can be filled again later. */
    @Override
    public void close() {
        if (arena != null) arena.close();
        arena = null;
        y = u = v = null;
        width = height = 0;
    }
}
