package com.sneakyav.client.video.media;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Incremental IVF parser (32-byte "DKIF" header, then 12-byte frame headers: size u32, pts u64, little-endian). The
 * only container the mod reads: the server packages everything as IVF segments, so there is no general demuxer on
 * the client. Frames are usable as soon as their bytes are in. Sizes are checked; a bad stream throws. IVF
 * timestamps are ignored: a frame's place in the segment is what schedules it.
 */
public final class IvfReader implements FrameStream {
    /** Largest compressed frame accepted (a 1080p keyframe at a high rate is 200-500 KB): the protocol's bound. */
    public static final int MAX_FRAME = com.sneakyav.protocol.VideoMessage.MAX_IVF_FRAME;
    /** Largest number of frames in one segment (one GOP; 10 s at 60 fps). */
    public static final int MAX_FRAMES = com.sneakyav.protocol.VideoMessage.MAX_SEG_FRAMES;

    private final DataInputStream in;
    public final String fourcc;
    public final int width, height;
    private int index;

    public IvfReader(InputStream raw) throws IOException {
        in = new DataInputStream(raw);
        byte[] hdr = new byte[32];
        in.readFully(hdr);
        ByteBuffer b = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(0) != 0x46494B44) throw new IOException("not IVF");
        int headerLength = b.getShort(6) & 0xFFFF;
        fourcc = new String(hdr, 8, 4, StandardCharsets.US_ASCII);
        width = b.getShort(12) & 0xFFFF;
        height = b.getShort(14) & 0xFFFF;
        if (headerLength < 32 || headerLength > 1024) throw new IOException("bad IVF header length " + headerLength);
        in.skipNBytes(headerLength - 32);
    }

    @Override
    public Frame next() throws IOException {
        byte[] fh = new byte[12];
        int r = in.readNBytes(fh, 0, 12);
        if (r == 0) return null;
        if (r < 12) throw new EOFException("truncated IVF frame header");
        int size = ByteBuffer.wrap(fh).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
        if (size < 0 || size > MAX_FRAME) throw new IOException("bad IVF frame size " + Integer.toUnsignedString(size));
        if (index >= MAX_FRAMES) throw new IOException("more than " + MAX_FRAMES + " frames in a segment");
        byte[] data = in.readNBytes(size);
        if (data.length < size) throw new EOFException("truncated IVF frame");
        return new Frame(index++, data);
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
