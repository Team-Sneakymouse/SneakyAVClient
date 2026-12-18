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
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    /** A WAV built by hand: [format] 1 (PCM), 0xFFFE (EXTENSIBLE, with [subformat]) or anything else. */
    private static byte[] wavBytes(int format, int subformat, int channels, int rate, int bits, byte[] data, boolean listChunk) {
        int fmtSize = format == 0xFFFE ? 40 : 16;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(12 + 8 + fmtSize + (listChunk ? 8 + 5 + 1 : 0) + 8 + data.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(b.capacity() - 8).put("WAVE".getBytes());
        if (listChunk) b.put("LIST".getBytes()).putInt(5).put(new byte[5]).put((byte) 0); // odd size: padded
        b.put("fmt ".getBytes()).putInt(fmtSize).putShort((short) format).putShort((short) channels).putInt(rate)
                .putInt(rate * channels * bits / 8).putShort((short) (channels * bits / 8)).putShort((short) bits);
        if (format == 0xFFFE) {
            b.putShort((short) 22).putShort((short) bits).putInt(0).putShort((short) subformat)
                    .put(new byte[] {0, 0, 0, 0, 0x10, 0, (byte) 0x80, 0, 0, (byte) 0xAA, 0, 0x38, (byte) 0x9B, 0x71});
        }
        b.put("data".getBytes()).putInt(data.length).put(data);
        return b.array();
    }

    /** Decoded length, the samples let go whatever the check finds. */
    private static int length(Path file) throws IOException {
        Pcm pcm = AudioDecoder.decode(file);
        try {
            return pcm.length;
        } finally {
            pcm.free();
        }
    }

    private static Path write(Path dir, String name, byte[] bytes) throws IOException {
        return java.nio.file.Files.write(dir.resolve(name), bytes);
    }

    @Test
    void wavIsReadHereAndOnlyAsPcm(@TempDir Path dir) throws Exception {
        // a second of mono at 8, 16 and 24 bits, plain and EXTENSIBLE, with a chunk to skip
        for (int bits : new int[] {8, 16, 24}) {
            byte[] data = new byte[48_000 * bits / 8];
            for (int format : new int[] {1, 0xFFFE}) {
                assertEquals(48_000, length(write(dir, "pcm" + bits + "-" + format + ".wav", wavBytes(format, 1, 1, 48_000, bits, data, true))), bits + "-bit, format " + format);
            }
        }
        // 24-bit samples come out at 16-bit scale: 0x400000 is half of full scale
        byte[] half = new byte[3 * 4800];
        for (int i = 0; i < 4800; i++) half[3 * i + 2] = 0x40;
        Pcm loud = AudioDecoder.decode(write(dir, "half.wav", wavBytes(1, 1, 1, 48_000, 24, half, false)));
        try {
            assertEquals(16384, loud.get(100), 1);
        } finally {
            loud.free();
        }
        // not PCM: float, ADPCM, EXTENSIBLE float, 32-bit
        for (byte[] bad : List.of(wavBytes(3, 0, 1, 48_000, 32, new byte[400], false), wavBytes(2, 0, 1, 48_000, 16, new byte[400], false),
                wavBytes(0xFFFE, 3, 1, 48_000, 32, new byte[400], false), wavBytes(1, 1, 1, 48_000, 32, new byte[400], false))) {
            assertThrows(IOException.class, () -> AudioDecoder.decode(write(dir, "bad.wav", bad)));
        }
        // a data chunk claiming more than the file holds plays what's there
        byte[] cut = wavBytes(1, 1, 1, 48_000, 16, new byte[9600], false);
        java.nio.ByteBuffer.wrap(cut).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(cut.length - 9600 - 4, Integer.MAX_VALUE);
        assertEquals(4800, length(write(dir, "cut.wav", cut)));
        // a data length of 0 (or 0xFFFFFFFF), as streaming writers leave it, is to the end of the file
        for (int declared : new int[] {0, -1}) {
            byte[] streamed = wavBytes(1, 1, 1, 48_000, 16, new byte[9600], false);
            java.nio.ByteBuffer.wrap(streamed).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(streamed.length - 9600 - 4, declared);
            assertEquals(4800, length(write(dir, "streamed.wav", streamed)), "declared " + declared);
        }
    }

    @Test
    void aWavWithTwoFormatChunksIsRefusedAsOnTheServer(@TempDir Path dir) throws Exception {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(12 + 2 * 24 + 8 + 200).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(b.capacity() - 8).put("WAVE".getBytes());
        b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(48_000).putInt(96_000).putShort((short) 2).putShort((short) 16);
        b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(48_000).putInt(96_000).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes()).putInt(200).put(new byte[200]);
        IOException e = assertThrows(IOException.class, () -> AudioDecoder.decode(write(dir, "two.wav", b.array())));
        assertEquals("WAV file has more than one format chunk", e.getMessage());
    }

    @Test
    void aWavFloodedWithChunksIsRefusedAfterABoundedNumber(@TempDir Path dir) throws Exception {
        int chunks = 2000;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(12 + 8 * chunks + 24 + 8 + 200).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(b.capacity() - 8).put("WAVE".getBytes());
        for (int i = 0; i < chunks; i++) b.put("JUNK".getBytes()).putInt(0);
        b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(48_000).putInt(96_000).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes()).putInt(200).put(new byte[200]);
        IOException e = assertThrows(IOException.class, () -> AudioDecoder.decode(write(dir, "flood.wav", b.array())));
        assertTrue(e.getMessage().contains("chunks"), e.getMessage());
        // a few chunks before the audio are fine
        java.nio.ByteBuffer few = java.nio.ByteBuffer.allocate(12 + 8 * 10 + 24 + 8 + 200).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        few.put("RIFF".getBytes()).putInt(few.capacity() - 8).put("WAVE".getBytes());
        for (int i = 0; i < 10; i++) few.put("JUNK".getBytes()).putInt(0);
        few.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(48_000).putInt(96_000).putShort((short) 2).putShort((short) 16);
        few.put("data".getBytes()).putInt(200).put(new byte[200]);
        assertEquals(100, length(write(dir, "few.wav", few.array())));
    }

    @Test
    void aMidiFileCalledWavIsRefusedWithoutJavaSound(@TempDir Path dir) throws Exception {
        // a standard MIDI file: Java Sound's readers would synthesize it; nothing here hands bytes to them
        byte[] midi = {'M', 'T', 'h', 'd', 0, 0, 0, 6, 0, 0, 0, 1, 0, 96, 'M', 'T', 'r', 'k', 0, 0, 0, 4, 0, (byte) 0xFF, 0x2F, 0};
        IOException e = assertThrows(IOException.class, () -> AudioDecoder.decode(write(dir, "song.wav", midi)));
        assertEquals("not an Ogg or WAV file", e.getMessage());
        byte[] rmid = {'R', 'I', 'F', 'F', 26, 0, 0, 0, 'R', 'M', 'I', 'D', 'd', 'a', 't', 'a', 26, 0, 0, 0};
        assertThrows(IOException.class, () -> AudioDecoder.decode(write(dir, "rmid.wav", rmid)));
        // the decoder's classes don't use Java Sound at all
        for (String name : List.of("AudioDecoder", "AudioDecoder$Mono", "AudioDecoder$Ident", "AudioDecoder$Bits")) {
            try (var in = AudioDecoder.class.getResourceAsStream(name + ".class")) {
                String bytes = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
                assertFalse(bytes.contains("javax/sound"), name + " refers to Java Sound");
            }
        }
    }

    @Test
    void theBytesChooseTheDecoderNotTheName(@TempDir Path dir) throws Exception {
        byte[] ogg;
        try (var in = getClass().getResourceAsStream("/tone-44k-stereo.ogg")) {
            ogg = in.readAllBytes();
        }
        assertTrue(length(write(dir, "really-ogg.wav", ogg)) > 0);
        assertEquals(4800, length(write(dir, "really-wav.ogg", wavBytes(1, 1, 1, 48_000, 16, new byte[9600], false))));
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
        assertTrue(length(file) > 44_100, "the audio after it");
    }
}
