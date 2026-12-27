package com.sneakyav.client.video.media;

import java.lang.foreign.MemorySegment;

/**
 * One decoded 8-bit 4:2:0 picture as the decoder hands it out. Only valid inside the decoder's sink callback: the
 * decoder reuses or frees the planes afterwards. Strides are in bytes; chroma planes are ceil(w/2) x ceil(h/2).
 */
public record Picture(int width, int height, MemorySegment y, int strideY, MemorySegment u, MemorySegment v, int strideUV) {
    public int chromaHeight() {
        return (height + 1) / 2;
    }
}
