package com.sneakyav.client.video.media;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IvfReaderTest {
    static byte[] header(int w, int h) {
        return ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).put("DKIF".getBytes()).putShort((short) 0).putShort((short) 32)
                .put("AV01".getBytes()).putShort((short) w).putShort((short) h).putInt(30).putInt(1).putInt(0).putInt(0).array();
    }

    static byte[] frame(long pts, byte[] data) {
        return ByteBuffer.allocate(12 + data.length).order(ByteOrder.LITTLE_ENDIAN).putInt(data.length).putLong(pts).put(data).array();
    }

    static byte[] ivf(byte[]... frames) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(header(640, 360));
        for (int i = 0; i < frames.length; i++) out.writeBytes(frame(1000 + i, frames[i]));
        return out.toByteArray();
    }

    @Test
    void readsHeaderAndFramesInOrderIgnoringTimestamps() throws IOException {
        IvfReader r = new IvfReader(new ByteArrayInputStream(ivf(new byte[]{1, 2}, new byte[0], new byte[]{3})));
        assertEquals("AV01", r.fourcc);
        assertEquals(640, r.width);
        assertEquals(360, r.height);
        FrameStream.Frame a = r.next(), b = r.next(), c = r.next();
        assertEquals(0, a.index());
        assertArrayEquals(new byte[]{1, 2}, a.data());
        assertEquals(1, b.index());
        assertEquals(0, b.data().length);
        assertEquals(2, c.index());
        assertNull(r.next());
    }

    @Test
    void refusesWhatIsNotIvf() {
        byte[] bad = ivf();
        bad[0] = 'X';
        assertThrows(IOException.class, () -> new IvfReader(new ByteArrayInputStream(bad)));
        assertThrows(IOException.class, () -> new IvfReader(new ByteArrayInputStream(new byte[10])));
    }

    @Test
    void refusesTruncatedAndOversizedFrames() throws IOException {
        byte[] whole = ivf(new byte[100]);
        IvfReader cut = new IvfReader(new ByteArrayInputStream(java.util.Arrays.copyOf(whole, whole.length - 1)));
        assertThrows(IOException.class, cut::next);
        IvfReader cutHeader = new IvfReader(new ByteArrayInputStream(java.util.Arrays.copyOf(whole, 32 + 5)));
        assertThrows(IOException.class, cutHeader::next);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(header(16, 16));
        out.writeBytes(ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(IvfReader.MAX_FRAME + 1).putLong(0).array());
        IvfReader huge = new IvfReader(new ByteArrayInputStream(out.toByteArray()));
        assertThrows(IOException.class, huge::next);
        // a negative (u32 above 2^31) size too
        out.reset();
        out.writeBytes(header(16, 16));
        out.writeBytes(ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(-5).putLong(0).array());
        IvfReader negative = new IvfReader(new ByteArrayInputStream(out.toByteArray()));
        assertThrows(IOException.class, negative::next);
    }
}
