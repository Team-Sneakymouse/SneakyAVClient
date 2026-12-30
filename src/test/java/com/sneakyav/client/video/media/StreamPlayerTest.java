package com.sneakyav.client.video.media;

import com.sneakyav.client.video.decode.VideoDecoder;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The player against a fake decoder, an in-memory source and a clock the test moves. */
class StreamPlayerTest {
    static final long S = 1_000_000_000L;

    /** Decodes every frame into a 2 x 2 picture whose first luma byte is the frame's first data byte. */
    static class FakeDecoder implements VideoDecoder {
        final MemorySegment y = Arena.global().allocate(4), u = Arena.global().allocate(1), v = Arena.global().allocate(1);
        int flushes;

        @Override
        public void decode(byte[] data, Sink sink) {
            y.set(java.lang.foreign.ValueLayout.JAVA_BYTE, 0, data[data.length - 1]);
            sink.accept(new Picture(2, 2, y, 2, u, v, 1));
        }

        @Override public void flush() { flushes++; }
        @Override public String name() { return "fake"; }
        @Override public void close() { }
    }

    /** Segments of 10 frames whose data byte is the frame number within the feed (mod 128). */
    /**
     * The smallest temporal unit Bitstream lets through, carrying {@code id} in its last byte (the frame's): a temporal
     * delimiter, a sequence header if it is a segment's first, and one shown frame (a key frame first).
     */
    static byte[] tu(int id, boolean first) {
        byte[] td = {0x12, 0}, seq = {0x0A, 1, 0}, frame = {0x32, 2, (byte) (first ? 0x10 : 0x30), (byte) id};
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(td);
        if (first) out.writeBytes(seq);
        out.writeBytes(frame);
        return out.toByteArray();
    }

    static final class MemorySource implements SegmentSource {
        final List<long[]> opened = new CopyOnWriteArrayList<>();
        final int n;

        MemorySource() {
            this(10);
        }

        /** Segments of {@code n} frames. */
        MemorySource(int n) {
            this.n = n;
        }

        @Override
        public FrameStream open(String rendition, long index, long fileIndex) throws IOException {
            opened.add(new long[]{index, fileIndex});
            byte[][] frames = new byte[n][];
            for (int k = 0; k < n; k++) frames[k] = tu((int) ((fileIndex * n + k) % 128), k == 0);
            return new IvfReader(new ByteArrayInputStream(IvfReaderTest.ivf(frames)));
        }
    }

    static FrameBuffer await(StreamPlayer p, long frame) throws InterruptedException {
        long deadline = System.nanoTime() + 5 * S;
        while (System.nanoTime() < deadline) {
            FrameBuffer f = p.take();
            if (f != null) {
                if (f.frame == frame) return f;
                p.release(f);
            }
            Thread.sleep(5);
        }
        throw new AssertionError("frame " + frame + " never came");
    }

    @Test
    void lateJoinerLandsOnTheFrameDueNowThenFollowsTheClockAndStopsAtTheEnd() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, false, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(13));
        MemorySource source = new MemorySource();
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                () -> { }, 2, 15, "test")) {
            FrameBuffer f = await(p, 13);
            p.release(f);
            assertEquals(1, source.opened.getFirst()[0], "joined at the segment holding frame 13");
            assertTrue(p.dropped.get() >= 3, "frames 10-12 decoded but not shown");

            clock.set(schedule.dueNanos(25));
            p.release(await(p, 25));

            clock.set(schedule.dueNanos(31)); // past the third and last segment
            long deadline = System.nanoTime() + 5 * S;
            while (!p.ended && System.nanoTime() < deadline) { // the render thread keeps taking frames
                FrameBuffer last = p.take();
                if (last != null) p.release(last);
                Thread.sleep(5);
            }
            assertTrue(p.ended);
            assertEquals(0, p.errors.get());
        }
    }

    @Test
    void loopingFeedFetchesFilesModuloTheCount() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, true, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(72));
        MemorySource source = new MemorySource();
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                () -> { }, 2, 15, "loop")) {
            FrameBuffer f = await(p, 72);
            p.release(f);
            assertEquals(7, source.opened.getFirst()[0]);
            assertEquals(1, source.opened.getFirst()[1]);
        }
    }

    @Test
    void reportsATransportFailureOnceWhenNoSegmentArrives() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 0, false, true);
        AtomicInteger failures = new AtomicInteger();
        SegmentSource broken = (r, i, f) -> {
            throw new IOException("connection refused");
        };
        try (StreamPlayer p = new StreamPlayer(schedule, broken, () -> S, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                failures::incrementAndGet, 2, 15, "broken")) {
            long deadline = System.nanoTime() + 5 * S;
            while (p.errors.get() < 4 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(1, failures.get());
        }
    }

    @Test
    void pausedPlayerFetchesNothing() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, true, false);
        MemorySource source = new MemorySource();
        try (StreamPlayer p = new StreamPlayer(schedule, source, () -> S, () -> true, new Semaphore(1), () -> null, FakeDecoder::new,
                () -> { }, 2, 15, "paused")) {
            Thread.sleep(200);
            assertEquals(0, source.opened.size());
            assertEquals(0, p.decoded.get());
        }
    }

    @Test
    void tooFarIntoASegmentToCatchUpItStartsAtTheNextOneAndDecodesNothingBefore() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, false, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(15)); // half way: 1.5x can't catch up before frame 20
        MemorySource source = new MemorySource();
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                () -> { }, 2, 15, "late")) {
            Thread.sleep(200);
            assertEquals(2, source.opened.getFirst()[0], "opened the next segment");
            assertEquals(0, p.decoded.get(), "nothing decoded before it is due");
            clock.set(schedule.dueNanos(20));
            p.release(await(p, 20));
            assertTrue(p.decoded.get() <= 3, "frame 20 and at most 2 ahead: " + p.decoded.get());
        }
    }

    @Test
    void aLaterSegmentPickedToJoinAtIsOpenedOnceAndPlaysWhenDue() throws Exception {
        // 30 fps, 120-frame segments, joining at frame 60: too far in to catch up, so segment 1 (frame 120) two
        // seconds later. Its start is far beyond what counts as near (2 ahead + 15 behind)
        Schedule schedule = new Schedule(0, 30, 1, 120, 3, false, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(60));
        MemorySource source = new MemorySource(120);
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                () -> { }, 2, 15, "join")) {
            for (long f = 60; f <= 120; f += 5) { // the clock walks up to the segment
                clock.set(schedule.dueNanos(f));
                Thread.sleep(40);
            }
            p.release(await(p, 120));
            for (long f = 121; f <= 125; f++) {
                clock.set(schedule.dueNanos(f));
                p.release(await(p, f));
            }
            assertEquals(1, source.opened.size(), "opened once");
            assertEquals(1, source.opened.getFirst()[0]);
        }
    }

    @Test
    void anOlderTimestampCreditsNoTimeTwice() {
        DecodeBudget b = new DecodeBudget(10, 2); // 10 frames a second
        long ms = 1_000_000L;
        assertEquals(0, b.take(2, 1000 * ms)); // starts full
        assertTrue(b.take(2, 1100 * ms) > 0); // one frame earned
        assertTrue(b.take(2, 1000 * ms) > 0, "an older timestamp (another thread's) credits nothing and moves nothing back");
        assertTrue(b.take(2, 1150 * ms) > 0, "only 1100..1150 is new: 1.5 frames");
        assertEquals(0, b.take(2, 1200 * ms));
    }

    @Test
    void aSlowOpenOfTheNextSegmentIsCaughtUpInsideIt() throws Exception {
        // 60 fps, 180-frame segments, played from frame 0; going on to segment 1, its open takes 350 ms (21 frames,
        // more than the 15 a late frame may lag)
        Schedule schedule = new Schedule(0, 60, 1, 180, 3, false, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(0));
        MemorySource frames = new MemorySource(180);
        java.util.concurrent.CountDownLatch seen = new java.util.concurrent.CountDownLatch(1); // all of segment 0
        SegmentSource slow = (rendition, index, fileIndex) -> {
            if (index == 1) {
                try {
                    seen.await(); // it opens a little before its start: the clock mustn't jump past frames still to be taken
                } catch (InterruptedException e) {
                    throw new java.io.InterruptedIOException();
                }
                clock.set(schedule.dueNanos(180) + 350_000_000L); // from segment 1's start, whenever it opens
            }
            return frames.open(rendition, index, fileIndex);
        };
        try (StreamPlayer p = new StreamPlayer(schedule, slow, clock::get, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                () -> { }, 2, 15, "slow-next")) {
            for (int f = 0; f < 180; f++) { // segment 0 frame by frame, the clock following
                p.release(await(p, f));
                clock.set(schedule.dueNanos(f + 1));
            }
            seen.countDown();
            p.release(await(p, 201)); // segment 1, caught up to where the clock is after its open
            assertEquals(List.of(0L, 1L), frames.opened.stream().map(o -> o[0]).toList(), "segment 1 kept, opened once");
            assertEquals(1, p.seeks.get(), "the first join only");
        }
    }

    @Test
    void aSlowOpenIsCaughtUpFromWhereTheClockIsAfterIt() throws Exception {
        // 60 fps, 180-frame segments, joining at frame 0; the open takes 350 ms (21 frames)
        Schedule schedule = new Schedule(0, 60, 1, 180, 3, false, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(0));
        MemorySource frames = new MemorySource(180);
        SegmentSource slow = (rendition, index, fileIndex) -> {
            clock.addAndGet(350_000_000L);
            return frames.open(rendition, index, fileIndex);
        };
        try (StreamPlayer p = new StreamPlayer(schedule, slow, clock::get, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                () -> { }, 2, 15, "slow-open")) {
            p.release(await(p, 21)); // caught up inside segment 0, from where the clock was once it opened
            assertEquals(1, frames.opened.size(), "segment 0 kept, not given up for the next");
            assertEquals(1, p.seeks.get());
        }
    }

    @Test
    void aCatchUpWithinTheBudgetIsntGivenUpForLagging() throws Exception {
        // 60 fps, 180-frame segments, joining at frame 60: at 1.5x the decoder meets the clock at frame 180, so it
        // decodes from the keyframe, unseen, for a second or two, far more than 15 frames behind the clock meanwhile
        Schedule schedule = new Schedule(0, 60, 1, 180, 3, false, false);
        long base = schedule.dueNanos(60), t0 = System.nanoTime();
        MemorySource source = new MemorySource(180);
        try (StreamPlayer p = new StreamPlayer(schedule, source, () -> base + System.nanoTime() - t0, () -> true, new Semaphore(1),
                () -> "r", FakeDecoder::new, () -> { }, 2, 15, "catch-up")) {
            long deadline = System.nanoTime() + 6 * S;
            FrameBuffer first = null;
            while (first == null && System.nanoTime() < deadline) {
                first = p.take();
                if (first == null) Thread.sleep(5);
            }
            assertNotNull(first, "a frame was shown");
            assertTrue(first.frame >= 60 && first.frame < 180, "shown from the segment it joined: " + first.frame);
            p.release(first);
            assertEquals(1, source.opened.size(), "never gave the segment up");
            assertEquals(0, source.opened.getFirst()[0]);
            assertEquals(1, p.seeks.get());
        }
    }

    @Test
    void theNextSegmentAfterAShortFileIsOpenedOnceWhenNear() throws Exception {
        // the last file of a looping feed is short (4 of 120 frames): the next segment starts 116 frames after it ends
        Schedule schedule = new Schedule(0, 30, 1, 120, 2, true, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(120));
        SegmentSource source = new SegmentSource() {
            final MemorySource full = new MemorySource(120), shortOne = new MemorySource(4);
            final List<long[]> opened = new CopyOnWriteArrayList<>();

            @Override
            public FrameStream open(String rendition, long index, long fileIndex) throws IOException {
                opened.add(new long[]{index});
                return (fileIndex == 1 ? shortOne : full).open(rendition, index, fileIndex);
            }

            @Override
            public String toString() {
                return opened.stream().map(o -> Long.toString(o[0])).toList().toString();
            }
        };
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                () -> { }, 2, 15, "short")) {
            for (long f = 120; f <= 123; f++) {
                clock.set(schedule.dueNanos(f));
                p.release(await(p, f));
            }
            for (long f = 125; f <= 240; f += 5) { // the clock walks on to the next segment
                clock.set(schedule.dueNanos(f));
                Thread.sleep(20);
            }
            p.release(await(p, 240));
            assertEquals("[1, 2]", source.toString(), "each opened once");
            assertEquals(0, p.errors.get());
        }
    }

    @Test
    void aSegmentThePushServerSkippedIsLeftAtOnceAndPlayResumesAtTheNext() throws Exception {
        skipTo(21);
    }

    @Test
    void aSkipPastSeveralSegmentsIsOneSkipNoErrors() throws Exception {
        skipTo(23); // 21 and 22 are never sent: 23 starting prunes 20 as well, which the reader sees as the skip
    }

    /** A clock at real speed from frame 570: segment 19 whole, 20 only half, then the server goes on to {@code next}. */
    private void skipTo(int next) throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 30, 40, false, false);
        long base = schedule.dueNanos(570), t0 = System.nanoTime();
        java.util.function.LongSupplier clock = () -> base + System.nanoTime() - t0;
        PushSource push = new PushSource(5000, PushSourceTest.BUDGET);
        java.util.function.LongFunction<byte[]> segment = i -> {
            byte[][] frames = new byte[30][];
            for (int k = 0; k < 30; k++) frames[k] = tu((int) ((i * 30 + k) % 128), k == 0);
            return IvfReaderTest.ivf(frames);
        };
        byte[] s19 = segment.apply(19), s20 = segment.apply(20), sNext = segment.apply(next);
        push.onChunk("r", 19, 0, s19.length, s19);
        push.onChunk("r", 20, 0, s20.length, java.util.Arrays.copyOf(s20, s20.length / 2)); // the rest never comes
        AtomicLong first21At = new AtomicLong(-1); // the clock when segment next's first frame was taken
        try (StreamPlayer p = new StreamPlayer(schedule, push, clock::getAsLong, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                () -> { }, 2, 15, "skip")) {
            Thread render = Thread.ofVirtual().start(() -> { // takes each frame as it is due
                while (!Thread.currentThread().isInterrupted() && first21At.get() < 0) {
                    FrameBuffer f = p.take();
                    if (f != null) {
                        if (f.frame >= next * 30L) first21At.set(clock.getAsLong());
                        p.release(f);
                    }
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            long until = System.nanoTime() + 5 * S;
            while (push.waiting() == 0 && System.nanoTime() < until) Thread.sleep(5);
            assertTrue(push.waiting() > 0, "the player waits for the rest of 20");
            push.onChunk("r", next, 0, sNext.length, sNext); // the server went on
            render.join(10_000);
            assertTrue(first21At.get() > 0, "segment " + next + " played");
            assertTrue(first21At.get() < schedule.dueNanos(next * 30L + 30), "within one segment of its start, not after the 5 s wait");
            assertEquals(1, p.skips.get(), "one skip, straight to the segment sent");
            assertEquals(0, p.errors.get(), "a skip isn't a failure");
        }
    }

    @Test
    void decodingIsHeldToOneAndAHalfTimesTheFrameRate() throws Exception {
        // a clock far ahead of a feed whose units are all hidden-frame heavy would make it decode flat out
        DecodeBudget b = DecodeBudget.forScreen(30);
        long t = 0, frames = 0;
        for (int i = 0; i < 1000; i++) {
            long wait = b.take(5, t);
            if (wait == 0) frames += 5;
            else t += wait;
        }
        double seconds = t / 1e9;
        assertTrue(frames <= 15 + 45 * seconds + 5, frames + " frames in " + seconds + " s");
        assertTrue(frames >= 45 * seconds - 5, frames + " frames in " + seconds + " s");
    }

    /** Like FakeDecoder, but frames whose data byte is odd give no picture (a hidden frame, say). */
    static final class GappyDecoder implements VideoDecoder {
        final FakeDecoder inner = new FakeDecoder();

        @Override
        public void decode(byte[] data, Sink sink) {
            if (data[data.length - 1] % 2 == 0) inner.decode(data, sink);
        }

        @Override public void flush() { }
        @Override public String name() { return "gappy"; }
        @Override public void close() { }
    }

    @Test
    void aUnitThatDoesntGiveExactlyOnePictureFailsItsSegment() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, true, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(0));
        try (StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), clock::get, () -> true, new Semaphore(1), () -> "r",
                GappyDecoder::new, () -> { }, 2, 15, "gappy")) {
            long deadline = System.nanoTime() + 5 * S;
            while (p.errors.get() == 0 && System.nanoTime() < deadline) {
                clock.addAndGet(S / 30);
                FrameBuffer f = p.take();
                if (f != null) {
                    assertTrue(f.filled());
                    assertEquals(0, f.frame % 2, "frame " + f.frame);
                    p.release(f);
                }
                Thread.sleep(5);
            }
            assertTrue(p.lastError.contains("gave no picture"), p.lastError);
        }
        VideoDecoder twice = new FakeDecoder() {
            @Override
            public void decode(byte[] data, Sink sink) {
                super.decode(data, sink);
                super.decode(data, sink);
            }
        };
        try (StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), () -> 0L, () -> true, new Semaphore(1), () -> "r",
                () -> twice, () -> { }, 2, 15, "twice")) {
            long deadline = System.nanoTime() + 5 * S;
            while (p.errors.get() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(p.lastError.contains("more than one picture"), p.lastError);
        }
    }

    @Test
    void closeFreesEveryBufferEvenWhenTheWorkerWasBlocked() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, true, false);
        Semaphore noPermits = new Semaphore(0); // the worker takes a buffer, then blocks on the decode pool
        StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), () -> 0L, () -> true, noPermits, () -> "r",
                FakeDecoder::new, () -> { }, 2, 15, "blocked");
        Thread.sleep(200);
        p.close();
        assertTrue(p.awaitExit(2000));
        assertTrue(p.buffersFreed());
        assertEquals(0, p.bufferBytes());

        StreamPlayer q = new StreamPlayer(schedule, new MemorySource(), () -> 0L, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, () -> { }, 2, 15, "normal");
        await(q, 0); // the test holds this frame; a screen gives it back before closing, this one doesn't need to
        q.close();
        assertTrue(q.awaitExit(2000));
        assertTrue(q.buffersFreed());
        assertEquals(0, q.bufferBytes());
    }

    /** A decoder whose decode can't be interrupted: it ends only when the test opens the gate. */
    static final class StuckDecoder implements VideoDecoder {
        final java.util.concurrent.CountDownLatch gate;
        final FakeDecoder inner = new FakeDecoder();

        StuckDecoder(java.util.concurrent.CountDownLatch gate) {
            this.gate = gate;
        }

        @Override
        public void decode(byte[] data, Sink sink) {
            while (gate.getCount() > 0) {
                try {
                    gate.await();
                } catch (InterruptedException ignored) { // like a native decode: it doesn't care
                }
            }
            inner.decode(data, sink);
        }

        @Override public void flush() { }
        @Override public String name() { return "stuck"; }
        @Override public void close() { }
    }

    @Test
    void theReservationComesBackOnlyWhenTheThreadHasEnded() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, true, false);
        Budget budget = new Budget("test", 1000);
        assertTrue(budget.tryReserve(600));
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), () -> 0L, () -> true, new Semaphore(1), () -> "r",
                () -> new StuckDecoder(gate), () -> { }, 2, 15, "stuck", 4096, 2304, budget, 600);
        Thread.sleep(200); // the worker is inside decode, holding a buffer
        p.close(); // doesn't wait
        Thread.sleep(200);
        assertEquals(600, budget.used()); // still held: the worker still owns its buffer and decoder
        assertTrue(!p.buffersFreed());
        gate.countDown();
        assertTrue(p.awaitExit(2000));
        assertEquals(0, budget.used());
        assertTrue(p.buffersFreed());
    }

    @Test
    void theReservationComesBackWhenTheThreadEndsBeforeClose() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, true, false);
        Budget budget = new Budget("test", 1000);
        assertTrue(budget.tryReserve(300));
        // a decoder factory that fails ends the thread on its own (an Error isn't caught by the loop)
        StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), () -> 0L, () -> true, new Semaphore(1), () -> "r",
                () -> { throw new OutOfMemoryError("test"); }, () -> { }, 2, 15, "dies", 4096, 2304, budget, 300);
        assertTrue(p.awaitExit(2000));
        assertEquals(300, budget.used()); // not closed yet: the screen may still hold a frame
        p.close();
        assertEquals(0, budget.used());
        assertTrue(p.buffersFreed());
    }

    @Test
    void transportFailureIsReportedAlsoAfterFramesWereShown() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 0, false, true);
        AtomicInteger failures = new AtomicInteger();
        MemorySource good = new MemorySource();
        SegmentSource diesAfterOne = (r, i, f) -> {
            if (i > 0) throw new IOException("HTTP 403");
            return good.open(r, i, f);
        };
        AtomicLong clock = new AtomicLong(0);
        try (StreamPlayer p = new StreamPlayer(schedule, diesAfterOne, clock::get, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, failures::incrementAndGet, 2, 15, "dies")) {
            p.release(await(p, 0));
            clock.set(schedule.dueNanos(12));
            long deadline = System.nanoTime() + 10 * S;
            while (failures.get() == 0 && System.nanoTime() < deadline) {
                FrameBuffer f = p.take();
                if (f != null) p.release(f);
                Thread.sleep(10);
            }
            assertEquals(1, failures.get());
        }
    }

    @Test
    void aSegmentWithoutPicturesOrRefusedAtItsStartFails() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 0, true, false);
        AtomicInteger failures = new AtomicInteger();
        VideoDecoder silent = new FakeDecoder() {
            @Override
            public void decode(byte[] data, Sink sink) { } // frames in, no pictures out
        };
        long t0 = System.nanoTime();
        java.util.function.LongSupplier fast = () -> S + (System.nanoTime() - t0) * 4; // the clock runs 4x: segments end soon
        try (StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), fast, () -> true, new Semaphore(1), () -> "r",
                () -> silent, failures::incrementAndGet, 2, 15, "silent")) {
            long deadline = System.nanoTime() + 5 * S;
            while (failures.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(1, failures.get());
            assertTrue(p.lastError.contains("no picture"), p.lastError);
        }
        VideoDecoder refusing = new FakeDecoder() {
            @Override
            public String admit(byte[] sequenceHeader) {
                return "only 8-bit video is supported";
            }
        };
        try (StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), () -> S, () -> true, new Semaphore(1), () -> "r",
                () -> refusing, () -> { }, 2, 15, "refused")) {
            long deadline = System.nanoTime() + 5 * S;
            while (p.errors.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(p.lastError.contains("8-bit"), p.lastError);
            assertEquals(0, p.decoded.get());
        }
    }

    @Test
    void theDecoderFollowsTheRenditionSegmentsCameInNotTheOneAskedFor() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 0, true, false);
        MemorySource memory = new MemorySource();
        SegmentSource source = (r, index, file) -> { // asked "hi"; odd segments came in "lo" (push after a switch)
            FrameStream in = memory.open(r, index, file);
            String came = index % 2 == 1 ? "lo" : null;
            return new FrameStream() {
                public Frame next() throws IOException { return in.next(); }
                public void close() throws IOException { in.close(); }
                public String rendition() { return came; }
            };
        };
        FakeDecoder dec = new FakeDecoder();
        AtomicLong clock = new AtomicLong(schedule.dueNanos(0)); // moved frame by frame, however slow the machine is
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, () -> true, new Semaphore(1),
                () -> "hi", () -> dec, () -> { }, 2, 15, "tagged")) {
            for (int f = 0; f <= 25; f++) { // segments 0, 1 (lo) and 2 (hi) decoded
                clock.set(schedule.dueNanos(f));
                p.release(await(p, f));
            }
            assertTrue(dec.flushes >= 2, "flushed at each change, not only on a change of what was asked: " + dec.flushes);
            for (int f = 26; f <= 35; f++) {
                clock.set(schedule.dueNanos(f));
                p.release(await(p, f));
            }
            assertEquals("lo", p.segmentRendition);
        }
    }

    @Test
    void anEndedFeedPlaysAgainAfterAnyCorrectionBack() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, false, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(29)); // too far into the last segment: the next is past the end
        try (StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), clock::get, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, () -> { }, 2, 15, "end")) {
            long deadline = System.nanoTime() + 5 * S;
            while (!p.ended && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(p.ended);
            clock.set(schedule.dueNanos(21)); // back by less than a segment: still inside the feed
            p.release(await(p, 21));
        }
    }

    @Test
    void nothingStartsBeforeTheClockIsKnownAndAnEndedFeedComesBackWhenTheClockMovesBack() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, false, false);
        MemorySource source = new MemorySource();
        java.util.concurrent.atomic.AtomicBoolean synced = new java.util.concurrent.atomic.AtomicBoolean(false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(500)); // an unsynced clock far past the end
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, synced::get, new Semaphore(1), () -> "r",
                FakeDecoder::new, () -> { }, 2, 15, "sync")) {
            Thread.sleep(200);
            assertEquals(0, source.opened.size());
            assertTrue(!p.ended);
            synced.set(true);
            long deadline = System.nanoTime() + 5 * S;
            while (!p.ended && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(p.ended); // the clock says it's over
            clock.set(schedule.dueNanos(2)); // the corrected clock says it isn't
            p.release(await(p, 2));
            assertTrue(!p.ended);
        }
    }

    @Test
    void picturesLargerThanTheFeedAreRefused() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, true, false);
        try (StreamPlayer p = new StreamPlayer(schedule, new MemorySource(), () -> 0L, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, () -> { }, 2, 15, "big", 1, 1, null, 0)) { // the fake decoder makes 2 x 2 pictures
            long deadline = System.nanoTime() + 5 * S;
            while (p.errors.get() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(p.errors.get() > 0, "decoded " + p.decoded.get() + " dropped " + p.dropped.get() + " seeks " + p.seeks.get());
            assertTrue(String.valueOf(p.lastError).contains("larger than the feed"), p.lastError);
            assertEquals(null, p.take());
        }
    }

    @Test
    void aSegmentThatStallsMidwayCountsAsFailed() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 0, false, true);
        AtomicInteger failures = new AtomicInteger();
        MemorySource good = new MemorySource();
        SegmentSource stalls = (r, i, f) -> { // opens fine (200, good header), then dies after two frames
            FrameStream inner = good.open(r, i, f);
            return new FrameStream() {
                int n;

                @Override
                public Frame next() throws IOException {
                    if (++n > 2) throw new IOException("segment stalled for 5000 ms");
                    return inner.next();
                }

                @Override
                public void close() throws IOException {
                    inner.close();
                }
            };
        };
        AtomicLong clock = new AtomicLong(0);
        try (StreamPlayer p = new StreamPlayer(schedule, stalls, clock::get, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, failures::incrementAndGet, 2, 15, "stalls")) {
            long deadline = System.nanoTime() + 10 * S;
            while (failures.get() == 0 && System.nanoTime() < deadline) {
                clock.addAndGet(S / 30);
                FrameBuffer f = p.take();
                if (f != null) p.release(f);
                Thread.sleep(10);
            }
            assertEquals(1, failures.get());
        }
    }

    @Test
    void aBusyOriginIsWaitedForNotCountedAsAFailure() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 0, false, true);
        AtomicInteger failures = new AtomicInteger();
        SegmentSource busy = (r, i, f) -> {
            throw new SegmentSource.Busy(50);
        };
        try (StreamPlayer p = new StreamPlayer(schedule, busy, () -> S, () -> true, new Semaphore(1), () -> "r", FakeDecoder::new,
                failures::incrementAndGet, 2, 15, "busy")) {
            Thread.sleep(600);
            assertTrue(p.busy.get() >= 4, "busy " + p.busy.get());
            assertEquals(0, failures.get());
            assertEquals(0, p.errors.get());
        }
    }

    @Test
    void theLastSegmentIsOpenedOnceThoughDecodingFinishesItEarly() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, false, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(21)); // in the last segment (frames 20-29)
        MemorySource source = new MemorySource();
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, () -> { }, 30, 15, "last")) { // 30 ahead: the whole segment decodes at once
            p.release(await(p, 21));
            clock.set(schedule.dueNanos(28)); // still inside the last segment; frame 29 decodes ahead of it
            long deadline = System.nanoTime() + 2 * S;
            while (!p.ended && System.nanoTime() < deadline) {
                FrameBuffer f = p.take();
                if (f != null) p.release(f);
                Thread.sleep(5);
            }
            assertTrue(p.ended);
            Thread.sleep(300);
            assertEquals(1, source.opened.stream().filter(o -> o[0] == 2).count());
        }
    }

    @Test
    void aSegmentThatEndsCleanlyButShortCountsAsFailed() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 0, false, true);
        AtomicInteger failures = new AtomicInteger();
        SegmentSource truncated = (r, i, f) -> { // a valid file with 4 of its 10 frames
            byte[][] frames = new byte[4][];
            for (int k = 0; k < 4; k++) frames[k] = tu(k, k == 0);
            return new IvfReader(new ByteArrayInputStream(IvfReaderTest.ivf(frames)));
        };
        AtomicLong clock = new AtomicLong(0);
        try (StreamPlayer p = new StreamPlayer(schedule, truncated, clock::get, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, failures::incrementAndGet, 2, 15, "short")) {
            long deadline = System.nanoTime() + 10 * S;
            while (failures.get() == 0 && System.nanoTime() < deadline) {
                clock.addAndGet(S / 30);
                FrameBuffer f = p.take();
                if (f != null) p.release(f);
                Thread.sleep(10);
            }
            assertEquals(1, failures.get());
            assertTrue(String.valueOf(p.lastError).contains("4 of 10"), p.lastError);
        }
    }

    @Test
    void theFeedsLastFileMayBeShort() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 2, false, false); // 2 files; the second has 4 frames
        MemorySource full = new MemorySource();
        SegmentSource lastShort = (r, i, f) -> {
            if (f < 1) return full.open(r, i, f);
            byte[][] frames = new byte[4][];
            for (int k = 0; k < 4; k++) frames[k] = tu(10 + k, k == 0);
            return new IvfReader(new ByteArrayInputStream(IvfReaderTest.ivf(frames)));
        };
        AtomicLong clock = new AtomicLong(schedule.dueNanos(11));
        try (StreamPlayer p = new StreamPlayer(schedule, lastShort, clock::get, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, () -> { }, 30, 15, "lastshort")) {
            p.release(await(p, 11));
            clock.set(schedule.dueNanos(13));
            long deadline = System.nanoTime() + 2 * S;
            while (!p.ended && System.nanoTime() < deadline) {
                FrameBuffer f = p.take();
                if (f != null) p.release(f);
                Thread.sleep(5);
            }
            assertTrue(p.ended);
            assertEquals(0, p.errors.get());
        }
    }

    @Test
    void cleanupThatThrowsStillGivesTheReservationBack() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 3, true, false);
        Budget budget = new Budget("test", 1000);
        assertTrue(budget.tryReserve(400));
        VideoDecoder throwsOnClose = new FakeDecoder() {
            @Override public void close() { throw new IllegalStateException("close failed"); }
        };
        SegmentSource closeThrows = (r, i, f) -> {
            FrameStream inner = new MemorySource().open(r, i, f);
            return new FrameStream() {
                @Override public Frame next() throws IOException { return inner.next(); }
                @Override public void close() { throw new IllegalStateException("stream close failed"); }
            };
        };
        StreamPlayer p = new StreamPlayer(schedule, closeThrows, () -> 0L, () -> true, new Semaphore(1), () -> "r",
                () -> throwsOnClose, () -> { }, 2, 15, "throws", 4096, 2304, budget, 400);
        Thread.sleep(200);
        p.close();
        assertTrue(p.awaitExit(2000));
        assertEquals(0, budget.used());
    }

    @Test
    void aClockMovedFarBackDropsWhatWasQueuedAndJoinsAgainAtTheFrameDueNow() throws Exception {
        Schedule schedule = new Schedule(0, 30, 1, 10, 0, true, false);
        AtomicLong clock = new AtomicLong(schedule.dueNanos(300));
        MemorySource source = new MemorySource();
        try (StreamPlayer p = new StreamPlayer(schedule, source, clock::get, () -> true, new Semaphore(1), () -> "r",
                FakeDecoder::new, () -> { }, 2, 15, "jump")) {
            p.release(await(p, 300));
            Thread.sleep(100); // frames 301-302 are decoded ahead and queued
            clock.set(schedule.dueNanos(40)); // a better PING sample: the server is 260 frames earlier than we thought
            p.release(await(p, 40)); // not stuck behind the queued 301-302, and no long sleep
            assertTrue(p.seeks.get() >= 2);
        }
    }
}
