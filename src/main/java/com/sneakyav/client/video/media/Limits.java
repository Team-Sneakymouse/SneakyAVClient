package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;

/** What a client accepts from a server before it allocates anything. */
public final class Limits {
    private Limits() { }

    /** Sizes the server may ask for: they become GPU textures, so they stay within what HELLO advertised. */
    public static boolean acceptable(VideoMessage.Screen s, VideoMessage.Manifest m) {
        if (!VideoMessage.CODEC_AV1.equals(m.codec())) return false;
        for (VideoMessage.Rendition r : m.renditions()) {
            if (r.width() < 16 || r.height() < 16 || r.width() > 3840 || r.height() > 2160) return false;
            if (!r.name().matches("[A-Za-z0-9_]{1,32}")) return false;
        }
        if (s.kind() == VideoMessage.KIND_MAPS) {
            if (s.cols() < 1 || s.rows() < 1 || s.cols() > 32 || s.rows() > 32 || s.mapIds().size() != s.cols() * s.rows()) return false;
            if (new java.util.HashSet<>(s.mapIds()).size() != s.mapIds().size()) return false; // a map once per screen
            if (s.pictureWidth() > 0) // on part of its maps: a part that is there, and not so narrow that nothing fits in
                return s.pictureWidth() >= 16 && s.pictureHeight() >= 16 && s.pictureX() + s.pictureWidth() <= s.cols() * 128
                        && s.pictureY() + s.pictureHeight() <= s.rows() * 128;
            // tiles are sized from one rendition: every rendition must give tiles of at least 16 x 16 pixels
            for (VideoMessage.Rendition r : m.renditions())
                if (r.width() < s.cols() * 16 || r.height() < s.rows() * 16) return false;
            return true;
        }
        return s.kind() == VideoMessage.KIND_QUAD;
    }

    /**
     * Pictures dav1d holds at most as {@link com.sneakyav.client.video.decode.Dav1dDecoder} sets it up (one thread,
     * max_frame_delay 1, no film grain output): 8 reference slots, the frame being decoded and the one being output.
     */
    public static final int DAV1D_PICTURES = 10;

    /**
     * One 8-bit 4:2:0 picture as dav1d's own allocator sizes it (dav1d_default_picture_alloc in src/picture.c), plus
     * the 63 bytes our allocator asks malloc for on top to align it to 64: what each picture is charged.
     */
    public static long dav1dPictureBytes(int w, int h) {
        long alignedW = (w + 127L) & ~127L, alignedH = (h + 127L) & ~127L;
        long strideY = alignedW, strideUV = alignedW >> 1;
        if ((strideY & 1023) == 0) strideY += 64;
        if ((strideUV & 1023) == 0) strideUV += 64;
        return strideY * alignedH + 2 * strideUV * (alignedH >> 1) + 64 + 63;
    }

    /** One 4:2:0 8-bit picture at dav1d's widest strides. */
    static long yuvBytes(int w, int h) {
        return maxStride(w) * h + 2L * maxStride((w + 1) / 2) * ((h + 1) / 2);
    }

    /** What one GPU object (texture or buffer) is counted to cost beyond its pixels: alignment and driver bookkeeping. */
    static final long GPU_OBJECT_OVERHEAD = 8 << 10;
    /** Size of one target's uniform buffer (VideoParams). */
    static final long UNIFORM_BYTES = com.sneakyav.client.video.gpu.VideoParams.SIZE;

    /**
     * GPU side of an awake screen, freed when it sleeps: {@code targets} RGBA targets covering {@code refW x refH}
     * with a uniform buffer each, and the plane sets for the largest picture the feed may send ({@code maxW x maxH}),
     * plus {@link #GPU_OBJECT_OVERHEAD} per object. An estimate: drivers don't report what they really use.
     */
    public static long gpuNeeded(int refW, int refH, int maxW, int maxH, int planeSets, int targets) {
        long objects = 2L * targets + 3L * planeSets;
        return (long) refW * refH * 4 + targets * UNIFORM_BYTES + planeSets * yuvBytes(maxW, maxH) + objects * GPU_OBJECT_OVERHEAD;
    }

    /**
     * Decoding side of an awake screen, freed when its player's thread ends: the frame buffers and dav1d's pictures
     * (both at their real allocation size), plus dav1d's per-pixel block state and fixed context (an estimate: dav1d
     * doesn't report those).
     */
    public static long decodeNeeded(int maxW, int maxH, int frameBuffers) {
        long px = (long) maxW * maxH;
        return frameBuffers * yuvBytes(maxW, maxH) + DAV1D_PICTURES * dav1dPictureBytes(maxW, maxH) + 2 * px + (4L << 20);
    }

    /**
     * The widest row stride dav1d gives a plane {@code width} pixels wide (its allocator rounds to 128 and adds 64 when
     * the result is a multiple of 1024). A picture with a wider stride is refused, so the estimates above hold.
     */
    public static long maxStride(int width) {
        return ((width + 127L) & ~127L) + 64;
    }
}
