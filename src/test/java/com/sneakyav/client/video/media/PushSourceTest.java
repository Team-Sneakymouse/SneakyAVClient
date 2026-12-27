package com.sneakyav.client.video.media;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PushSourceTest {
    static final Budget BUDGET = new Budget("test", 64L << 20);
    @Test
    void reassemblesChunksAndEndsAtTheTotal() throws IOException {
        byte[] seg = IvfReaderTest.ivf(new byte[]{1, 2, 3}, new byte[]{4});
        PushSource src = new PushSource(500, BUDGET);
        src.onChunk("r", 3, 0, -1, java.util.Arrays.copyOfRange(seg, 0, 40));
        src.onChunk("r", 3, 50, -1, new byte[]{9, 9}); // out of order: dropped
        src.onChunk("r", 3, 40, seg.length, java.util.Arrays.copyOfRange(seg, 40, seg.length));
        try (FrameStream s = src.open("any", 3, 3)) {
            assertArrayEquals(new byte[]{1, 2, 3}, s.next().data());
            assertArrayEquals(new byte[]{4}, s.next().data());
            assertNull(s.next());
        }
    }

    @Test
    void streamsWhileTheSegmentFillsAndEndsOnAnEmptyFinalChunk() throws Exception {
        byte[] seg = IvfReaderTest.ivf(new byte[]{7}, new byte[]{8});
        PushSource src = new PushSource(2000, BUDGET);
        src.onChunk("r", 0, 0, -1, java.util.Arrays.copyOfRange(seg, 0, 45));
        Thread late = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            }
            src.onChunk("r", 0, 45, -1, java.util.Arrays.copyOfRange(seg, 45, seg.length));
            src.onChunk("r", 0, seg.length, seg.length, new byte[0]);
        });
        try (FrameStream s = src.open("r", 0, 0)) {
            assertArrayEquals(new byte[]{7}, s.next().data());
            assertArrayEquals(new byte[]{8}, s.next().data());
            assertNull(s.next());
        }
        late.join();
    }

    @Test
    void aSizeThatDisagreesIsDroppedAndASegmentSentAgainWithAnotherSizeStartsOver() throws IOException {
        byte[] old = IvfReaderTest.ivf(new byte[]{1, 2, 3}, new byte[]{4});
        byte[] fresh = IvfReaderTest.ivf(new byte[]{5});
        PushSource src = new PushSource(500, BUDGET);
        src.onChunk("r", 3, 0, old.length, java.util.Arrays.copyOfRange(old, 0, 40));
        src.onChunk("r", 3, 40, old.length + 7, java.util.Arrays.copyOfRange(old, 40, old.length)); // another size: dropped
        src.onChunk("r", 3, 40, 41, java.util.Arrays.copyOfRange(old, 40, old.length)); // past its own size: dropped
        src.onChunk("r", 3, 0, fresh.length, fresh); // the feed changed: the segment again, from its start
        try (FrameStream s = src.open("r", 3, 3)) {
            assertArrayEquals(new byte[]{5}, s.next().data());
            assertNull(s.next());
        }
        src.onChunk("r", 4, 0, old.length, java.util.Arrays.copyOfRange(old, 0, 40));
        src.onChunk("r", 4, 0, old.length, java.util.Arrays.copyOfRange(old, 0, 40)); // the same again (a resume): ignored
        src.onChunk("r", 4, 40, old.length, java.util.Arrays.copyOfRange(old, 40, old.length));
        try (FrameStream s = src.open("r", 4, 4)) {
            assertArrayEquals(new byte[]{1, 2, 3}, s.next().data());
            assertArrayEquals(new byte[]{4}, s.next().data());
            assertNull(s.next());
        }
    }

    @Test
    void aSleepingSourceHoldsNothingAndAfterWakingJoinsAtTheNextWholeSegment() throws IOException {
        Budget budget = new Budget("t", 1 << 20);
        byte[] seg = IvfReaderTest.ivf(new byte[]{1, 2, 3}, new byte[]{4});
        PushSource src = new PushSource(50, budget);
        src.onChunk("r", 1, 0, seg.length, seg);
        src.onChunk("r", 2, 0, -1, java.util.Arrays.copyOfRange(seg, 0, 40));
        assertTrue(budget.used() > 0);
        src.setAsleep(true);
        assertEquals(0, budget.used(), "asleep: every buffer went back");
        assertEquals(0, src.held());
        src.onChunk("r", 2, 40, seg.length, java.util.Arrays.copyOfRange(seg, 40, seg.length));
        src.onChunk("r", 3, 0, seg.length, seg); // dropped as it comes
        assertEquals(0, budget.used());
        src.setAsleep(false);
        src.onChunk("r", 4, 20, -1, java.util.Arrays.copyOfRange(seg, 20, 40)); // mid-segment: its start was missed
        assertEquals(0, src.held());
        assertThrows(IOException.class, () -> src.open("r", 4, 4));
        src.onChunk("r", 5, 0, seg.length, seg);
        try (FrameStream s = src.open("r", 5, 5)) {
            assertArrayEquals(new byte[]{1, 2, 3}, s.next().data());
        }
        src.close();
        assertEquals(0, budget.used());
    }

    @Test
    void missingSegmentTimesOutAndOldOnesArePruned() {
        PushSource src = new PushSource(50, BUDGET);
        assertThrows(IOException.class, () -> src.open("r", 9, 9));
        for (long i = 0; i < 10; i++) src.onChunk("r", i, 0, -1, new byte[]{1});
        assertEquals(3, src.held());
        src.close();
        assertThrows(IOException.class, () -> src.open("r", 9, 9));
    }

    @Test
    void holdsOnlyAFewSegmentsWhateverIndicesArrive() {
        PushSource src = new PushSource(50, BUDGET);
        for (long i : new long[]{100, 5, 1_000_000, 7, 3, 99, 1}) {
            src.onChunk("r", i, 0, -1, new byte[]{1});
            assertTrue(src.held() <= PushSource.MAX_HELD);
        }
        for (long i = 50; i > 0; i--) src.onChunk("r", i, 0, -1, new byte[]{1}); // going backwards is never pruned by age
        assertEquals(PushSource.MAX_HELD, src.held());
    }

    @Test
    void refusesChunksPastTheSegmentCap() {
        PushSource src = new PushSource(50, BUDGET);
        src.onChunk("r", 0, Integer.MAX_VALUE - 1, -1, new byte[]{1, 2, 3});
        assertEquals(0, src.held());
    }

    @Test
    void pushedBytesCountAgainstTheSharedBudgetAndComeBackOnClose() throws Exception {
        Budget small = new Budget("small", 100_000);
        PushSource a = new PushSource(50, small), b = new PushSource(50, small);
        a.onChunk("r", 0, 0, -1, new byte[60_000]);
        assertTrue(small.used() >= 60_000);
        b.onChunk("r", 0, 0, -1, new byte[60_000]); // doesn't fit: dropped, nothing reserved
        assertTrue(small.used() < 100_000);
        assertThrows(java.io.IOException.class, () -> b.open("r", 0, 0).next()); // never arrived
        a.close();
        b.close();
        assertEquals(0, small.used());
    }

    @Test
    void twoRenditionsOfOneSegmentNeverMix() throws Exception {
        PushSource src = new PushSource(200, BUDGET);
        byte[] lo = IvfReaderTest.ivf(new byte[50], new byte[50], new byte[50]);
        byte[] hi = IvfReaderTest.ivf(new byte[50], new byte[50], new byte[50], new byte[50]);
        src.onChunk("lo", 5, 0, -1, java.util.Arrays.copyOfRange(lo, 0, 40)); // lo starts, then the server switches
        src.onChunk("hi", 5, 0, hi.length, hi);
        src.onChunk("lo", 5, 40, lo.length, java.util.Arrays.copyOfRange(lo, 40, lo.length));
        try (FrameStream s = src.open("hi", 5, 5)) {
            int n = 0;
            while (s.next() != null) n++;
            assertEquals(4, n);
        }
        try (FrameStream s = src.open("lo", 5, 5)) {
            int n = 0;
            while (s.next() != null) n++;
            assertEquals(3, n);
        }
        try (FrameStream s = src.open("other", 5, 5)) { // not here in that rendition: the one that came last
            int n = 0;
            while (s.next() != null) n++;
            assertEquals(4, n);
        }
        src.close();
    }

    @Test
    void growingCountsBothArraysWhileTheyExist() {
        Budget b = new Budget("b", 100_000);
        PushSource src = new PushSource(50, b);
        src.onChunk("r", 0, 0, -1, new byte[40_000]);
        src.onChunk("r", 0, 40_000, -1, new byte[30_000]); // needs 80 000 more while the old 40 000 still exist: no room
        assertEquals(40_000, b.used());
        src.close();
        assertEquals(0, b.used());
    }

    @Test
    void aZeroLengthReadReturnsAtOnceAndABadRangeThrows() throws Exception {
        PushSource src = new PushSource(5000, BUDGET);
        byte[] seg = IvfReaderTest.ivf(new byte[]{1});
        src.onChunk("r", 0, 0, seg.length, java.util.Arrays.copyOf(seg, 10)); // more is to come
        PushSource.Buffer b = new PushSource.Buffer(BUDGET, new java.util.concurrent.atomic.AtomicInteger());
        b.put(0, 100, new byte[10]);
        java.io.InputStream in = b.stream(5000);
        assertEquals(10, in.read(new byte[64], 0, 64));
        long t0 = System.nanoTime();
        assertEquals(0, in.read(new byte[64], 0, 0)); // not a 5 s wait for bytes nobody asked for
        assertTrue(System.nanoTime() - t0 < 1_000_000_000L);
        assertThrows(IndexOutOfBoundsException.class, () -> in.read(new byte[4], 2, 5));
        src.close();
    }

    @Test
    void aSegmentArrivingWhileItIsLookedUpIsFoundNotTakenForSkipped() throws Exception {
        PushSource src = new PushSource(5000, BUDGET);
        byte[] seg = IvfReaderTest.ivf(new byte[]{1});
        src.onChunk("r", 4, 0, seg.length, seg); // the server is at 4
        java.util.concurrent.CountDownLatch missed = new java.util.concurrent.CountDownLatch(1);
        Thread[] chunks = new Thread[1];
        src.afterMiss = () -> { // the reader has just missed 5: now 5 and then 6 arrive
            src.afterMiss = () -> { };
            chunks[0] = new Thread(() -> {
                src.onChunk("r", 5, 0, seg.length, seg);
                src.onChunk("r", 6, 0, seg.length, seg);
            });
            chunks[0].start();
            missed.countDown();
            // they wait for this lookup to finish (it decides with what it saw), never land in the middle of it
            while (chunks[0].getState() != Thread.State.BLOCKED && chunks[0].isAlive()) Thread.onSpinWait();
        };
        FrameStream in = src.open("r", 5, 5); // not Skipped: 5 is there by the next look
        assertTrue(missed.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertNotNull(in.next());
        chunks[0].join(5000);
        src.close();
    }
}
