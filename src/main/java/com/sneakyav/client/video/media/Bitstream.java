package com.sneakyav.client.video.media;

import java.io.IOException;

/**
 * The AV1 bitstream SneakyAV's packager makes (SneakyAV tools/package_vod.py, which checks its output the same way), and
 * nothing else, checked in Java before dav1d sees a byte. Per temporal unit: an empty temporal delimiter first; in the
 * first unit of a segment (only there, and there always) one sequence header right after it, handed to the decoder's
 * admission on its own; then frames as OBU_FRAME (hidden ones first, at most {@link #MAX_FRAMES}) of which only the last
 * is shown, or a lone frame header that shows an existing frame. No standalone tile groups, padding, metadata, tile
 * lists, redundant frame headers or reserved types, no OBU extensions (layers), every OBU with its size, nothing after
 * the shown frame. So what the decoder keeps and does per unit is bounded, and each unit gives exactly one picture
 * (which the player checks against what the decoder really gives).
 */
public final class Bitstream {
    private Bitstream() { }

    public static final int MAX_FRAMES = 8;
    static final int SEQUENCE_HEADER = 1, TEMPORAL_DELIMITER = 2, FRAME_HEADER = 3, FRAME = 6;

    /**
     * What a checked unit holds: the frames the decoder decodes for it (a frame shown again counts 0), and its sequence
     * header OBU (the first unit of a segment), else null.
     */
    public record Unit(int frames, byte[] sequenceHeader) { }

    /**
     * Checks temporal unit {@code tu}; {@code first}: the first of its segment.
     *
     * @throws IOException saying what isn't allowed
     */
    public static Unit check(byte[] tu, boolean first) throws IOException {
        if (tu.length < 2 || tu[0] != (TEMPORAL_DELIMITER << 3 | 2) || tu[1] != 0) throw refuse("no empty temporal delimiter first");
        int p = 2, index = 1, frames = 0, shown = 0;
        byte[] seq = null;
        while (p < tu.length) {
            int start = p, header = tu[p++] & 0xFF, type = (header >> 3) & 0xF;
            if ((header & 0x80) != 0 || (header & 0x4) != 0 || (header & 0x2) == 0)
                throw refuse("an OBU with the forbidden bit, an extension or no size");
            long size = 0;
            for (int i = 0; ; i++) { // leb128
                if (i == 8 || p >= tu.length) throw refuse("a broken OBU size");
                int b = tu[p++] & 0xFF;
                size |= (long) (b & 0x7F) << (7 * i);
                if ((b & 0x80) == 0) break;
            }
            if (size > tu.length - p) throw refuse("an OBU longer than its temporal unit");
            if (shown > 0) throw refuse("an OBU after the shown frame");
            int n = (int) size;
            switch (type) {
                case SEQUENCE_HEADER -> {
                    // still pictures (and their reduced header) aren't ours; the frame header bits below assume neither
                    if (!first || index != 1 || n == 0 || (tu[p] & 0x18) != 0)
                        throw refuse("a sequence header that isn't right after a segment's first delimiter, or for still pictures");
                    seq = java.util.Arrays.copyOfRange(tu, start, p + n);
                }
                case FRAME -> {
                    if (n < 2) throw refuse("a frame without tiles");
                    int b = tu[p] & 0xFF;
                    if ((b & 0x80) != 0) throw refuse("a frame OBU that shows an existing frame");
                    boolean showFrame = (b & 0x10) != 0;
                    if (showFrame) shown++;
                    if (first && frames == 0 && (((b >> 5) & 3) != 0 || !showFrame))
                        throw refuse("a segment that doesn't start with a shown key frame");
                    if (++frames > MAX_FRAMES) throw refuse("more than " + MAX_FRAMES + " frames in a unit");
                }
                case FRAME_HEADER -> {
                    if (n == 0 || (tu[p] & 0x80) == 0 || index != 1 || first)
                        throw refuse("a frame header that isn't a lone show-existing frame");
                    shown++; // nothing to decode
                }
                default -> throw refuse("OBU type " + type);
            }
            p += n;
            index++;
        }
        if (first && seq == null) throw refuse("a segment's first unit without a sequence header");
        if (shown != 1) throw refuse(shown + " shown frames in a unit");
        return new Unit(frames, seq);
    }

    private static IOException refuse(String why) {
        return new IOException("bitstream refused: " + why);
    }
}
