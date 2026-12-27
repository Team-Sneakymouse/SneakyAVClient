package com.sneakyav.client.video.media;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BitstreamTest {
    /**
     * Segments the packager made (src/test/resources/bitstream, a test pattern): every unit passes, the first of each
     * segment with its sequence header. To make them again, in a scratch folder:
     * {@code ffmpeg -f lavfi -i testsrc2=size=256x144:rate=10 -t 2.5 -pix_fmt yuv420p src.mp4}, then
     * {@code python3 <SneakyAV>/tools/package_vod.py src.mp4 out fixture --seg 10 --fps 10 --renditions t:128:72:60 --threads 2}
     * and copy {@code out/fixture/t/0.ivf} and {@code 1.ivf}.
     */
    @Test
    void thePackagersOutputPasses() throws IOException {
        for (int s = 0; s < 2; s++) {
            try (InputStream in = BitstreamTest.class.getResourceAsStream("/bitstream/" + s + ".ivf");
                 IvfReader r = new IvfReader(in)) {
                FrameStream.Frame f;
                int units = 0, frames = 0;
                while ((f = r.next()) != null) {
                    Bitstream.Unit u = Bitstream.check(f.data(), f.index() == 0);
                    assertEquals(f.index() == 0, u.sequenceHeader() != null);
                    frames += u.frames();
                    units++;
                }
                assertEquals(10, units);
                assertEquals(units, frames); // every frame decoded once (hidden ones are shown again later for free)
            }
        }
    }

    private static byte[] first() throws IOException {
        try (InputStream in = BitstreamTest.class.getResourceAsStream("/bitstream/0.ivf"); IvfReader r = new IvfReader(in)) {
            return r.next().data();
        }
    }

    private static byte[] obu(int type, byte... payload) {
        byte[] o = new byte[2 + payload.length];
        o[0] = (byte) (type << 3 | 2);
        o[1] = (byte) payload.length;
        System.arraycopy(payload, 0, o, 2, payload.length);
        return o;
    }

    private static byte[] cat(byte[]... parts) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    @Test
    void anythingElseIsRefused() throws IOException {
        byte[] key = first();
        assertNotNull(Bitstream.check(key, true).sequenceHeader());
        byte[] td = obu(2);
        byte[] shownInter = obu(6, (byte) 0x30, (byte) 0); // show_existing 0, frame_type 1, show_frame 1
        byte[] hidden = obu(6, (byte) 0x20, (byte) 0); // shown 0
        assertNull(Bitstream.check(cat(td, shownInter), false).sequenceHeader());
        assertEquals(3, Bitstream.check(cat(td, hidden, hidden, shownInter), false).frames());
        assertThrows(IOException.class, () -> Bitstream.check(key, false)); // a second sequence header mid-segment
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, shownInter), true)); // a first unit without one
        assertThrows(IOException.class, () -> Bitstream.check(cat(key, obu(5, (byte) 1)), true)); // metadata
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, obu(8, (byte) 0), shownInter), false)); // tile list
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, shownInter, obu(7, (byte) 0x30)), false)); // redundant
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, obu(9), shownInter), false)); // reserved
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, hidden), false)); // nothing shown
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, shownInter, shownInter), false)); // two shown
        byte[][] many = new byte[10][];
        many[0] = td;
        for (int i = 1; i < 9; i++) many[i] = hidden;
        many[9] = shownInter;
        assertThrows(IOException.class, () -> Bitstream.check(cat(many), false)); // 9 frames
        byte[] ext = cat(td, shownInter);
        ext[2] |= 0x4; // an extension (a layer)
        assertThrows(IOException.class, () -> Bitstream.check(ext, false));
        assertThrows(IOException.class, () -> Bitstream.check(cat(shownInter), false)); // no delimiter first
        byte[] cut = cat(td, shownInter);
        assertThrows(IOException.class, () -> Bitstream.check(java.util.Arrays.copyOf(cut, cut.length - 1), false));
        // what SVT-AV1 makes here and nothing else: no tile groups or padding, frame headers only to show an existing frame
        byte[] showExisting = obu(3, (byte) 0x80);
        assertEquals(0, Bitstream.check(cat(td, showExisting), false).frames()); // nothing to decode
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, obu(3, (byte) 0x30), obu(4, (byte) 0)), false)); // header + tiles
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, shownInter, obu(15, (byte) 0)), false)); // padding
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, obu(15, (byte) 0), shownInter), false));
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, hidden, showExisting), false)); // not alone
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, shownInter, hidden), false)); // after the shown one
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, obu(6, (byte) 0x30)), false)); // no tiles
        assertThrows(IOException.class, () -> Bitstream.check(cat(td, obu(6, (byte) 0xB0, (byte) 0)), false)); // FRAME + show_existing
        byte[] k = first(); // the sequence header must come right after the delimiter
        int seqLen = 2 + (k[3] & 0x7F);
        byte[] moved = cat(java.util.Arrays.copyOfRange(k, 0, 2), java.util.Arrays.copyOfRange(k, 2 + seqLen, k.length),
                java.util.Arrays.copyOfRange(k, 2, 2 + seqLen));
        assertThrows(IOException.class, () -> Bitstream.check(moved, true));
    }
}
