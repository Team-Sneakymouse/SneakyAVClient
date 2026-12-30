package com.sneakyav.client.video.decode;

import com.sneakyav.client.video.media.FrameStream;
import com.sneakyav.client.video.media.IvfReader;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Decodes a small synthetic clip (ffmpeg testsrc2, 160 x 90, 30 frames) with the dav1d bundled for this platform. */
class Dav1dDecoderTest {
    /** Kept from run to run rather than a temporary folder: Windows doesn't delete a library that is loaded. */
    private static final Path cache = Path.of("build", "test-natives").toAbsolutePath();

    @Test
    void decodesTheBundledFixtureThroughTheBundledLibrary() throws Exception {
        Path lib;
        try {
            lib = Natives.dav1d(cache);
        } catch (Natives.Unavailable e) {
            Assumptions.abort("no bundled dav1d for this platform: " + e.getMessage());
            return;
        }
        String version = Dav1dDecoder.load(lib);
        assertTrue(version.startsWith("1."), version);
        List<int[]> pictures = new ArrayList<>();
        long[] lumaSum = new long[1];
        try (InputStream in = getClass().getResourceAsStream("/fixtures/testsrc_160x90_30f.ivf");
             Dav1dDecoder dec = new Dav1dDecoder(1)) {
            IvfReader r = new IvfReader(in);
            assertEquals("AV01", r.fourcc);
            for (FrameStream.Frame f; (f = r.next()) != null; ) {
                dec.decode(f.data(), p -> {
                    pictures.add(new int[]{p.width(), p.height(), p.strideY(), p.strideUV()});
                    lumaSum[0] += p.y().get(java.lang.foreign.ValueLayout.JAVA_BYTE, 0) & 0xFF;
                });
            }
            assertTrue(dec.name().startsWith("dav1d"));
        }
        assertEquals(30, pictures.size());
        for (int[] p : pictures) {
            assertEquals(160, p[0]);
            assertEquals(90, p[1]);
            assertTrue(p[2] >= 160 && p[3] >= 80, "strides cover the picture");
        }
        assertTrue(lumaSum[0] > 0, "pictures carry data");
    }

    @Test
    void aFrameLargerThanTheScreensLimitIsRefusedByDav1dItself() throws Exception {
        Path lib;
        try {
            lib = Natives.dav1d(cache);
        } catch (Natives.Unavailable e) {
            Assumptions.abort("no bundled dav1d for this platform: " + e.getMessage());
            return;
        }
        Dav1dDecoder.load(lib);
        int[] pictures = new int[1];
        try (InputStream in = getClass().getResourceAsStream("/fixtures/testsrc_160x90_30f.ivf");
             Dav1dDecoder dec = new Dav1dDecoder(1, 160, 89)) { // one row short of the fixture's frames
            IvfReader r = new IvfReader(in);
            FrameStream.Frame f = r.next();
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> dec.decode(f.data(), p -> pictures[0]++));
        }
        assertEquals(0, pictures[0]);
        try (Dav1dDecoder exact = new Dav1dDecoder(1, 160, 90)) { // exactly the size: fine
            assertTrue(exact.name().startsWith("dav1d"));
        }
    }

    @Test
    void picturesComeFromOurAllocatorWithinTheBudgetOnePerUnitOnTheCallingThread() throws Exception {
        Path lib;
        try {
            lib = Natives.dav1d(cache);
        } catch (Natives.Unavailable e) {
            Assumptions.abort("no bundled dav1d for this platform: " + e.getMessage());
            return;
        }
        Dav1dDecoder.load(lib);
        long budget = com.sneakyav.client.video.media.Limits.DAV1D_PICTURES * com.sneakyav.client.video.media.Limits.dav1dPictureBytes(128, 72);
        Dav1dDecoder dec = new Dav1dDecoder(1, 128, 72);
        try {
            for (int s = 0; s < 2; s++) { // the packager's segments (128 x 72): hidden frames, frames shown again
                dec.flush();
                try (InputStream in = getClass().getResourceAsStream("/bitstream/" + s + ".ivf"); IvfReader r = new IvfReader(in)) {
                    for (FrameStream.Frame f; (f = r.next()) != null; ) {
                        var unit = com.sneakyav.client.video.media.Bitstream.check(f.data(), f.index() == 0);
                        if (unit.sequenceHeader() != null) assertNull(dec.admit(unit.sequenceHeader()));
                        int[] n = new int[1];
                        dec.decode(f.data(), p -> {
                            n[0]++;
                            assertEquals(128, p.width());
                            assertEquals(0, p.y().address() % 64, "aligned");
                        });
                        assertEquals(1, n[0], "segment " + s + " unit " + f.index());
                    }
                }
            }
            assertEquals(Thread.currentThread(), dec.callbackThread);
            assertTrue(dec.peakPictureBytes > 0 && dec.peakPictureBytes <= budget, dec.peakPictureBytes + " of " + budget);
            assertEquals(0, dec.peakPictureBytes % Dav1dDecoder.charged(Dav1dDecoder.layout(128, 72)[2]), "charged with the slack");
            assertEquals(0, dec.refusedPictures);
        } finally {
            dec.close();
        }
        assertEquals(0, dec.pictureBytes(), "every picture freed");

        long one = Dav1dDecoder.charged(Dav1dDecoder.layout(128, 72)[2]); // its bytes and the alignment slack
        Dav1dDecoder tight = new Dav1dDecoder(1, 128, 72, one); // room for one picture only
        try (InputStream in = getClass().getResourceAsStream("/bitstream/0.ivf"); IvfReader r = new IvfReader(in)) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> {
                for (FrameStream.Frame f; (f = r.next()) != null; ) tight.decode(f.data(), p -> { });
            });
            assertTrue(tight.refusedPictures > 0);
            assertTrue(tight.peakPictureBytes <= one);
        } finally {
            tight.close();
        }
        assertNotNull(Dav1dDecoder.refusal(257, 144, Dav1dDecoder.LAYOUT_I420, 8, 256, 144));
        assertNotNull(Dav1dDecoder.refusal(256, 145, Dav1dDecoder.LAYOUT_I420, 8, 256, 144));
        assertNotNull(Dav1dDecoder.refusal(256, 144, 3, 8, 256, 144));
        assertNotNull(Dav1dDecoder.refusal(256, 144, Dav1dDecoder.LAYOUT_I420, 10, 256, 144));
        assertNull(Dav1dDecoder.refusal(256, 144, Dav1dDecoder.LAYOUT_I420, 8, 256, 144));
        assertEquals(com.sneakyav.client.video.media.Limits.dav1dPictureBytes(1920, 1080),
                Dav1dDecoder.charged(Dav1dDecoder.layout(1920, 1080)[2])); // the reservation charges what malloc is asked for
    }

    @Test
    void aSegmentIsAdmittedFromItsSequenceHeader() throws Exception {
        Path lib;
        try {
            lib = Natives.dav1d(cache);
        } catch (Natives.Unavailable e) {
            Assumptions.abort("no bundled dav1d for this platform: " + e.getMessage());
            return;
        }
        Dav1dDecoder.load(lib);
        try (InputStream in = getClass().getResourceAsStream("/fixtures/testsrc_160x90_30f.ivf");
             Dav1dDecoder fits = new Dav1dDecoder(1, 160, 90); Dav1dDecoder narrow = new Dav1dDecoder(1, 159, 1000)) {
            IvfReader r = new IvfReader(in);
            byte[] first = com.sneakyav.client.video.media.Bitstream.check(r.next().data(), true).sequenceHeader();
            byte[] second = r.next().data();
            assertNull(fits.admit(first)); // the sequence header OBU on its own
            assertNotNull(narrow.admit(first)); // as many pixels, but wider than reserved
            assertNotNull(fits.admit(second)); // no sequence header
            assertNotNull(fits.admit(new byte[0]));
        }
        int i420 = Dav1dDecoder.LAYOUT_I420, bt709 = Dav1dDecoder.MC_BT709;
        assertNotNull(Dav1dDecoder.admission(0, 640, 360, i420, 1, bt709, 0, 640, 360)); // 10-bit
        assertNotNull(Dav1dDecoder.admission(0, 640, 360, 3, 0, bt709, 0, 640, 360)); // 4:4:4
        assertNull(Dav1dDecoder.admission(0, 640, 360, i420, 0, bt709, 0, 640, 360));
        assertNull(Dav1dDecoder.admission(0, 640, 360, i420, 0, Dav1dDecoder.MC_UNSPECIFIED, 0, 640, 360)); // taken as 709
        assertNotNull(Dav1dDecoder.admission(0, 640, 360, i420, 0, 6, 0, 640, 360)); // BT.601
        assertNotNull(Dav1dDecoder.admission(0, 640, 360, i420, 0, 0, 0, 640, 360)); // identity (RGB)
        assertNotNull(Dav1dDecoder.admission(0, 640, 360, i420, 0, bt709, 1, 640, 360)); // full range
    }

    @Test
    void eagainIsChosenPerOsAndAnUnknownOsIsRefused() {
        assertEquals(-11, Dav1dDecoder.eagain("Linux"));
        assertEquals(-11, Dav1dDecoder.eagain("Windows 11"));
        assertEquals(-35, Dav1dDecoder.eagain("Mac OS X"));
        assertEquals(-35, Dav1dDecoder.eagain("Darwin"));
        assertNull(Dav1dDecoder.eagain("FreeBSD"));
        assertNull(Dav1dDecoder.eagain("SunOS"));
    }

    @Test
    void refusesPicturesTheGpuPathCantShow() {
        assertNull(Dav1dDecoder.check(640, 360, Dav1dDecoder.LAYOUT_I420, 8, 704, 352, 1, 2, 3));
        assertNotNull(Dav1dDecoder.check(640, 360, 0, 8, 704, 0, 1, 0, 0));   // 4:0:0 (monochrome): no chroma planes
        assertNotNull(Dav1dDecoder.check(640, 360, 3, 8, 704, 704, 1, 2, 3)); // 4:4:4
        assertNotNull(Dav1dDecoder.check(640, 360, 1, 10, 704, 352, 1, 2, 3)); // 10-bit
        assertNotNull(Dav1dDecoder.check(640, 360, 1, 8, 600, 352, 1, 2, 3)); // luma stride under the width
        assertNotNull(Dav1dDecoder.check(0, 360, 1, 8, 704, 352, 1, 2, 3));
        assertNotNull(Dav1dDecoder.check(640, 360, 1, 8, 704, 352, 1, 0, 3)); // missing plane
    }

    @Test
    void theReleaseSizeMatchesTheAllocationLayout() {
        for (int w : new int[]{1, 127, 128, 1024, 1920, 2048, 3840}) for (int h : new int[]{1, 72, 1080, 2160})
            assertEquals(Dav1dDecoder.layout(w, h)[2], Dav1dDecoder.size(w, h), w + "x" + h);
    }
}
