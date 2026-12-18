package com.sneakysoundclient;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import com.jcraft.jogg.Packet;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioDecoderTest {

    @Test
    void aStereo44kOggDecodesToMono48kInPureJava() throws Exception {
        Path file = Path.of(getClass().getResource("/tone-44k-stereo.ogg").toURI());
        Pcm decoded = AudioDecoder.decode(file);
        short[] pcm = new short[decoded.length];
        for (int i = 0; i < pcm.length; i++) pcm[i] = decoded.get(i);
        decoded.free();
        // 2 s at 48 kHz.
        assertEquals(96_000, pcm.length, 200);
        // Still a 440 Hz tone: count rising zero crossings over the middle second.
        int crossings = 0;
        for (int i = 24_000; i < 72_000; i++) if (pcm[i - 1] < 0 && pcm[i] >= 0) crossings++;
        assertEquals(440, crossings, 3);
        int peak = 0;
        for (short v : pcm) peak = Math.max(peak, Math.abs(v));
        assertTrue(peak > 1000, "audible, peak " + peak);
    }

    private static Path wav(Path dir, float rate, int channels, int frames) throws IOException {
        Path file = dir.resolve("t" + (int) rate + "-" + channels + ".wav");
        AudioFormat format = new AudioFormat(rate, 16, channels, true, false);
        AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(new byte[frames * channels * 2]), format, frames),
                AudioFileFormat.Type.WAVE, file.toFile());
        return file;
    }

    @Test
    void oddRatesChannelsAndLengthsAreTurnedDown(@TempDir Path dir) throws Exception {
        Pcm ok = AudioDecoder.decode(wav(dir, 48_000, 1, 48_000));
        assertEquals(48_000, ok.length);
        ok.free();
        assertThrows(IOException.class, () -> AudioDecoder.decode(wav(dir, 1_000_000, 1, 100)), "sample rate");
        assertThrows(IOException.class, () -> AudioDecoder.decode(wav(dir, 4_000, 1, 100)), "sample rate");
        assertThrows(IOException.class, () -> AudioDecoder.decode(wav(dir, 48_000, 1, 48_000 * 3), 2, () -> false), "3 s over a 2 s limit");
        Path ogg = Path.of(getClass().getResource("/tone-44k-stereo.ogg").toURI());
        assertThrows(IOException.class, () -> AudioDecoder.decode(ogg, 1, () -> false), "2 s over a 1 s limit");
        assertEquals(0, Pcm.held(), "nothing held after failures");
    }

    @Test
    void aCancelledDecodeStopsAndLetsGoOfWhatItHeld(@TempDir Path dir) throws Exception {
        Path file = wav(dir, 44_100, 2, 44_100 * 5);
        int[] checks = {0};
        assertThrows(CancellationException.class, () -> AudioDecoder.decode(file, 600, () -> ++checks[0] > 2));
        assertEquals(0, Pcm.held());
    }

    @Test
    void streamingThroughTheResamplerInOddBlocksGivesTheSameAsOneBlock() throws Exception {
        float[] input = new float[10_007];
        for (int i = 0; i < input.length; i++) input[i] = (float) (Math.sin(i * 0.05) * 10_000);
        List<Float> whole = new ArrayList<>();
        Resampler one = new Resampler(44_100, 48_000);
        one.push(input, input.length, whole::add);
        one.finish(whole::add);
        List<Float> parts = new ArrayList<>();
        Resampler many = new Resampler(44_100, 48_000);
        for (int at = 0; at < input.length; at += 333) {
            int n = Math.min(333, input.length - at);
            many.push(Arrays.copyOfRange(input, at, at + n), n, parts::add);
        }
        many.finish(parts::add);
        assertEquals((int) (10_007L * 48_000 / 44_100), whole.size());
        assertEquals(whole, parts);
    }

    @Test
    void aVorbisCommentHeaderWhoseLengthsDontFitIsTurnedDown() throws Exception {
        assertThrows(IOException.class, () -> AudioDecoder.checkComment(comment(Integer.MAX_VALUE, 0)), "vendor");
        assertThrows(IOException.class, () -> AudioDecoder.checkComment(comment(4, 0x7FFFFFFF)), "comment count");
        AudioDecoder.checkComment(comment(4, 0));
    }

    /** A comment header packet: a vendor of the given length (4 bytes there) and a comment count. */
    private static Packet comment(int vendorLength, int count) {
        ByteBuffer data = ByteBuffer.allocate(7 + 4 + 4 + 4 + 1).order(ByteOrder.LITTLE_ENDIAN);
        data.put((byte) 3).put("vorbis".getBytes()).putInt(vendorLength).put("ABCD".getBytes()).putInt(count).put((byte) 1);
        Packet packet = new Packet();
        packet.packet_base = data.array();
        packet.packet = 0;
        packet.bytes = data.capacity();
        return packet;
    }

    @Test
    void aSetupHeaderAskingForHugeTablesIsTurnedDownBeforeAnythingIsAllocated() throws Exception {
        // 3.3 KB asking JOrbis for 256 codebooks of 16.7M entries (17 GB): without the check, a 1 GiB heap runs out
        // 581 bytes whose one residue table (79,507 rows) passes on its own, but 64 modes on a mapping of 16 submaps make
        // JOrbis build it 1,024 times: plain JOrbis runs a 1 GiB heap out in synthesis_init
        // and the same with 3 channels and coupling, read with JOrbis's channel width (1 bit, not the spec's 2)
        for (String name : List.of("/hostile-codebooks.ogg", "/hostile-residue.ogg", "/hostile-copies.ogg", "/hostile-copies3.ogg")) {
            Path file = Path.of(getClass().getResource(name).toURI());
            long before = Pcm.held();
            long t = System.nanoTime();
            IOException e = assertThrows(IOException.class, () -> AudioDecoder.decode(file));
            assertTrue(e.getMessage().contains("too big"), name + ": " + e.getMessage());
            if (name.contains("copies")) assertEquals("Vorbis tables too big", e.getMessage(), name);
            assertTrue(System.nanoTime() - t < 1_000_000_000L);
            assertEquals(before, Pcm.held());
        }
        // a real file's setup is far below the limit
        Path tone = Path.of(getClass().getResource("/tone-44k-stereo.ogg").toURI());
        Pcm pcm = AudioDecoder.decode(tone);
        assertTrue(pcm.length > 0);
        pcm.free();
    }

    @Test
    void codebooksJOrbisWouldLoopForeverOnAreTurnedDown() throws Exception {
        // plain JOrbis never returns from the dim 0 one (its lookup1 loop); dim 40 overflows the same loop's ints
        for (String name : List.of("/hostile-dim0.ogg", "/hostile-dim40.ogg")) {
            Path file = Path.of(getClass().getResource(name).toURI());
            IOException e = assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> assertThrows(IOException.class, () -> AudioDecoder.decode(file)));
            assertEquals("broken Vorbis codebook", e.getMessage(), name);
        }
        assertEquals(1, AudioDecoder.lookup1Values(1, 40));
        assertEquals(4, AudioDecoder.lookup1Values(17, 2));
        assertEquals(2, AudioDecoder.lookup1Values(8, 3));
    }

    @Test
    void anAudioPacketSpreadOverManyPagesIsTurnedDown(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        // good headers, then one packet that runs on through 40 full pages (2.6 MB) and never ends
        Path file = dir.resolve("big.ogg");
        try (var in = new java.util.zip.GZIPInputStream(getClass().getResourceAsStream("/hostile-bigpacket.ogg.gz"))) {
            java.nio.file.Files.copy(in, file);
        }
        IOException e = assertThrows(IOException.class, () -> AudioDecoder.decode(file));
        assertEquals("Vorbis packet too big", e.getMessage());
    }

    @Test
    void aPacketThatStartedOnAPageWithAnotherIsMeasuredWhole(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        // a page ends a small packet and starts the next: the pages after add up to under 1 MiB, the packet to 1.06 MiB
        Path file = dir.resolve("undercount.ogg");
        try (var in = new java.util.zip.GZIPInputStream(getClass().getResourceAsStream("/hostile-undercount.ogg.gz"))) {
            java.nio.file.Files.copy(in, file);
        }
        IOException e = assertThrows(IOException.class, () -> AudioDecoder.decode(file));
        assertEquals("Vorbis packet too big", e.getMessage());
    }

    @Test
    void thePlayableLimitsAreTheProtocols() {
        // the server's Playable: they change together, with the protocol
        assertEquals(List.of(8_000, 192_000, 8, 600),
                List.of(AudioDecoder.MIN_RATE, AudioDecoder.MAX_RATE, AudioDecoder.MAX_CHANNELS, AudioDecoder.MAX_SECONDS));
    }

    @Test
    void aPacketUnderTheLimitWhoseLastPageStartsTheNextDecodes(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        // 1,045,445 bytes of packet, and 59,925 of the next on its last page: the pages since it began add up to more
        // than 1 MiB, the packet itself doesn't
        Path file = dir.resolve("nearlimit.ogg");
        try (var in = new java.util.zip.GZIPInputStream(getClass().getResourceAsStream("/nearlimit.ogg.gz"))) {
            java.nio.file.Files.copy(in, file);
        }
        assertTrue(AudioDecoder.decode(file).length > 44_100, "the audio after it");
    }
}
