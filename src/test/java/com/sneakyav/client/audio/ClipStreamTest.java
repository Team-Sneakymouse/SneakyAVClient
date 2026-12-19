package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static com.sneakyav.client.audio.VoiceTesting.play;
import static com.sneakyav.client.audio.VoiceTesting.ramp;
import static com.sneakyav.client.audio.VoiceTesting.sample;
import static com.sneakyav.client.audio.VoiceTesting.source;
import static com.sneakyav.client.audio.VoiceTesting.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class ClipStreamTest {

    @TempDir Path dir;

    /** Reads {@code n} samples from {@code index} on as the engine would, and checks each against the timeline. */
    private void check(ClipStream stream, VoiceOps.Play play, int fileSamples, long index, int n) throws Exception {
        short[] block = new short[1000];
        for (long at = index; at < index + n; at += block.length) {
            long here = at;
            until("samples at " + at, () -> stream.ready(here, block.length));
            assertEquals(block.length, stream.read(at, block, block.length));
            for (int i = 0; i < block.length; i++) {
                int position = play.position(at + i);
                assertEquals(position < fileSamples ? sample(position) : 0, block[i], "at " + (at + i));
            }
            stream.advance(at + block.length);
        }
    }

    @Test
    void streamsFromTheMiddleAndRoundItsLoopPaddingTheEnd() throws Exception {
        int file = 700_000;
        // longer than is kept, so each time round decodes again; the last 500 samples are filling
        VoiceOps.Play play = play(1, file + 500, 100);
        try (ClipStream stream = new ClipStream(play, source(ramp(dir, file)), 650_000).begin()) {
            check(stream, play, file, 650_000, 1_500_000);
        }
    }

    @Test
    void aShortLoopAfterALongStartIsDecodedOnceAndKept() throws Exception {
        int file = 600_000;
        VoiceOps.Play play = play(1, file, file - 960);
        java.util.concurrent.atomic.AtomicInteger opened = new java.util.concurrent.atomic.AtomicInteger();
        Path ramp = ramp(dir, file);
        try (ClipStream stream = new ClipStream(play, source(ramp), 590_000).begin()) {
            check(stream, play, file, 590_000, 20_000);
            Files.delete(ramp); // it isn't read again
            check(stream, play, file, 610_000, 1_000_000);
        }
    }

    @Test
    void catchesUpWithAnEngineThatMovedOn() throws Exception {
        VoiceOps.Play play = play(1, 900_000, -1);
        try (ClipStream stream = new ClipStream(play, source(ramp(dir, 900_000)), 0).begin()) {
            until("full", () -> stream.ready(0, ClipStream.RING));
            stream.advance(800_000);
            check(stream, play, 900_000, 800_000, 100_000);
            until("over", () -> stream.endsBy(900_000));
            assertNull(stream.failure());
        }
    }

    @Test
    void silenceBeforeTheTimelineStarts() throws Exception {
        VoiceOps.Play play = play(1, 5000, -1);
        try (ClipStream stream = new ClipStream(play, source(ramp(dir, 5000)), -300).begin()) {
            until("decoded", () -> stream.ready(0, 5000));
            short[] out = new short[400];
            assertEquals(400, stream.read(-300, out, 400));
            assertEquals(0, out[299]);
            assertEquals(sample(0), out[300]);
        }
    }

    @Test
    void anotherPitchIsWhatTheServersMethodGives() throws Exception {
        pitched(96_000, 64_320);
        // not whole 20 ms blocks, and less than one
        pitched(96_500, 64_320);
        pitched(2_879, 1_920);
        pitched(700, 960);
        pitched(1_000, 1_920);
    }

    /** As Pitch.apply on the server: the whole clip read at the rate, then cut to whole frames. */
    private void pitched(int file, int length) throws Exception {
        int rate = (int) Math.floor(48_000.0 * file / length);
        Pcm whole = AudioDecoder.decode(ramp(dir, file));
        java.util.List<Short> expected = new java.util.ArrayList<>();
        Resampler resampler = new Resampler(rate, 48_000);
        float[] all = new float[file];
        for (int i = 0; i < file; i++) all[i] = whole.get(i);
        whole.free();
        Resampler.Out out = s -> expected.add((short) Math.max(-32768, Math.min(32767, Math.round(s))));
        resampler.push(all, file, out);
        resampler.finish(out);
        VoiceOps.Play play = new VoiceOps.Play(1, VoiceTesting.HASH, 0, 0, length, -1, rate, 1f, "music", 1f, VoiceOps.Place.FLAT);
        try (ClipStream stream = new ClipStream(play, source(ramp(dir, file)), 0).begin()) {
            until("decoded", () -> stream.endsBy(length));
            short[] got = new short[length];
            assertEquals(length, stream.read(0, got, length));
            for (int i = 0; i < length; i++) assertEquals(i < expected.size() ? expected.get(i) : 0, got[i], "at " + i);
        }
    }

    @Test
    void aLongLoopIsReadAgainFromTheSameOpenFile() throws Exception {
        int file = 600_000;
        VoiceOps.Play play = play(1, file, 0);
        Path ramp = ramp(dir, file);
        try (ClipStream stream = new ClipStream(play, source(ramp), 0).begin()) {
            check(stream, play, file, 0, 10_000);
            Files.delete(ramp);
            check(stream, play, file, 10_000, 1_500_000);
        }
    }

    @Test
    void decodersShareOneBudgetAndGiveItBack() throws Exception {
        until("others are done", () -> ClipStream.held() == 0);
        Path file = ramp(dir, 400_000);
        java.util.List<ClipStream> streams = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < VoiceEngine.MAX_VOICES; i++) { // each with a kept loop and the biggest tables there are
                VoiceOps.Play play = new VoiceOps.Play(i, VoiceTesting.HASH, 0, 0, 480_000, 0, 99_991, 1f, "music", 1f, VoiceOps.Place.FLAT);
                streams.add(new ClipStream(play, source(file), 0).begin());
            }
            for (ClipStream stream : streams) until("ready or not", () -> stream.ready(0, 1000));
            long refused = streams.stream().filter(stream -> stream.failure() instanceof ClipStream.NoRoom).count();
            assertTrue(refused > 0 && refused < 20, refused + " refused");
            assertTrue(ClipStream.held() > 0 && ClipStream.held() <= ClipStream.MAX_BYTES, ClipStream.held() + " bytes");
        } finally {
            streams.forEach(ClipStream::close);
        }
        until("given back", () -> ClipStream.held() == 0);
    }

    @Test
    void theRingIsCountedUntilTheVoiceIsClosed() throws Exception {
        until("others are done", () -> ClipStream.held() == 0);
        ClipStream stream = new ClipStream(play(1, 5000, -1), source(ramp(dir, 5000)), 0).begin();
        until("over", () -> stream.endsBy(5000));
        until("only the ring is left", () -> ClipStream.held() == 2L * ClipStream.RING);
        stream.close();
        assertEquals(0, ClipStream.held());
        new ClipStream(play(1, 5000, -1), source(ramp(dir, 5000)), 0).close(); // it never began
        assertEquals(0, ClipStream.held());
    }

    @Test
    void makingTablesCanBeStopped() {
        int[] rows = {0};
        org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CancellationException.class, () -> new Resampler(99_991, 48_000, () -> {
            if (++rows[0] == 10) throw new java.util.concurrent.CancellationException();
        }));
    }

    @Test
    void aFileThatIsntThereOrIsntAudioSaysSo() throws Exception {
        ClipStream none = new ClipStream(play(1, 5000, -1), source(null), 0);
        none.run();
        assertTrue(none.failure() instanceof ClipStream.NoFile);
        none.close();
        ClipStream text = new ClipStream(play(1, 5000, 0), source(Files.writeString(dir.resolve("a.ogg"), "not audio at all")), 0);
        text.run();
        assertNotNull(text.failure());
        text.close();
        assertFalse(text.failure() instanceof ClipStream.NoFile);
    }

    @Test
    void startingAndStoppingVoicesFastDoesntPileUpThreads() throws Exception {
        // each would skip through ten minutes of filling if it weren't stopped
        Path file = ramp(dir, 5000);
        java.util.List<ClipStream> streams = new java.util.ArrayList<>();
        for (int i = 0; i < 500; i++) {
            streams.add(new ClipStream(play(i, VoiceOps.MAX_LENGTH, 0), source(file), VoiceOps.MAX_LENGTH - 1).begin());
        }
        long threads = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("SneakyAVClient voice decoder")).count();
        assertTrue(threads > 0 && threads <= VoiceEngine.MAX_VOICES, threads + " threads");
        streams.forEach(ClipStream::close);
        assertEquals(0, ClipStream.waiting(), "closed ones don't wait for a turn");
        VoiceOps.Play play = play(1, 5000, -1);
        try (ClipStream next = new ClipStream(play, source(file), 0).begin()) {
            check(next, play, 5000, 0, 5000);
        }
        assertNull(streams.getLast().failure());
    }

    @Test
    void closingEndsTheThreadWhereverItIs() throws Exception {
        Path file = ramp(dir, 900_000);
        ClipStream stream = new ClipStream(play(1, 900_000, 0), source(file), 0);
        Thread thread = new Thread(stream::run);
        thread.start();
        until("waiting for room", () -> stream.ready(0, ClipStream.RING));
        stream.close();
        thread.join(5000);
        assertFalse(thread.isAlive());
        assertNull(stream.failure());
    }
}
