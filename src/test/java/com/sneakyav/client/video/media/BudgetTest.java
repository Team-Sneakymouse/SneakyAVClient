package com.sneakyav.client.video.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BudgetTest {
    @Test
    void reservesOnlyWhatFitsAndRefusesToGoNegative() {
        Budget b = new Budget("t", 100);
        assertTrue(b.tryReserve(60));
        assertFalse(b.tryReserve(41));
        assertTrue(b.tryReserve(40));
        b.release(100);
        assertEquals(0, b.used());
        assertThrows(IllegalStateException.class, () -> b.release(1));
    }

    @Test
    void videoMemoryEstimateCoversTargetsPlanesBuffersAndTheDecoder() {
        long yuv4k = 3904L * 2160 + 2L * 1984 * 1080; // one 4:2:0 picture at dav1d's widest strides
        assertEquals(yuv4k, Limits.yuvBytes(3840, 2160));
        assertEquals(704, Limits.maxStride(640));
        // GPU: RGBA targets + 3 plane sets
        assertEquals(3840L * 2160 * 4 + 112 + 3 * yuv4k + 11 * (8 << 10), Limits.gpuNeeded(3840, 2160, 3840, 2160, 3, 1));
        // dav1d's own picture sizes: rows and height rounded up to 128, a stride that is a multiple of 1024 padded by 64;
        // plus the 63 bytes of alignment slack our allocator asks malloc for
        long dav1d4k = 3840L * 2176 + 2L * 1920 * 1088 + 64 + 63;
        assertEquals(dav1d4k, Limits.dav1dPictureBytes(3840, 2160));
        assertEquals(1088L * 640 + 2L * 512 * 320 + 64 + 63, Limits.dav1dPictureBytes(1024, 576));
        // decoding: 3 frame buffers + dav1d's 10 pictures, block state and context
        assertEquals(3 * yuv4k + 10 * dav1d4k + 2L * 3840 * 2160 + (4L << 20), Limits.decodeNeeded(3840, 2160, 3));
        long uhd = Limits.gpuNeeded(3840, 2160, 3840, 2160, 3, 1) + Limits.decodeNeeded(3840, 2160, 3);
        long hd = Limits.gpuNeeded(1920, 1080, 1920, 1080, 3, 1) + Limits.decodeNeeded(1920, 1080, 3);
        // the default 384 MiB budget: one awake 4K screen, five at 1080p
        assertEquals(1, (384L << 20) / uhd);
        assertEquals(5, (384L << 20) / hd);
    }
}
