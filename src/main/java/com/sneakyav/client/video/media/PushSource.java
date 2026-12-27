package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Segments the server pushes through the game connection (PUSH transport: no extra port, works through a proxy).
 * SEGMENT messages carry byte ranges of an IVF segment in order; {@link #open} streams a segment while it fills.
 * Buffers are keyed by rendition and index, so bytes of two renditions of one segment never mix. The server picks the
 * rendition (it follows the client's WANT from the next segment on) and the client plays what arrives: the asked
 * rendition if it has it, else the segment in whichever rendition came last. Every segment starts with a keyframe, so
 * a size change is just a new sequence header for the decoder.
 */
public final class PushSource implements SegmentSource {
    /** Segments held at once: the one playing, the next, and room for a rendition switch. */
    static final int MAX_HELD = 4;

    private record Key(String rendition, long index) { }

    /** In arrival order (guarded by this), so "the one that came last" is well defined. */
    private final Map<Key, Buffer> buffers = new java.util.LinkedHashMap<>();
    private final long waitMs;
    private final Budget budget;
    private volatile boolean closed;
    /** The screen sleeps: nothing is held and chunks are thrown away (they are still acked, by the module). */
    private boolean asleep;
    /** The latest segment whose start has come (guarded by this): an earlier one not here whole won't come any more. */
    private volatile long newest = -1;

    /** @param budget compressed bytes shared by every screen's push buffers; a chunk that doesn't fit is dropped */
    public PushSource(long waitMs, Budget budget) {
        this.waitMs = waitMs;
        this.budget = budget;
    }

    /**
     * Network thread. Chunks of one segment arrive in order on one connection; anything else is dropped. A segment is
     * held only from its start (offset 0), so after a sleep the player joins at the next segment that comes whole. A
     * segment sent again from its start with another size (the feed changed) replaces what was held for it.
     */
    public synchronized void onChunk(String rendition, long index, int offset, int total, byte[] data) {
        if (closed || asleep) return;
        if (total > VideoMessage.MAX_SEGMENT || offset < 0 || (long) offset + data.length > VideoMessage.MAX_SEGMENT) return;
        Key key = new Key(rendition, index);
        Buffer held = buffers.get(key);
        if (held != null && offset == 0 && total >= 0 && held.total() >= 0 && held.total() != total) drop(key);
        if (!buffers.containsKey(key)) {
            if (offset != 0) return; // its start was missed: nothing to decode from
            // the server sends a screen's segments one after the other: a later one starting means an earlier one
            // still unfinished was given up. Marked first, so a reader of one pruned next sees the skip, not a drop
            if (index > newest) {
                newest = index;
                for (Map.Entry<Key, Buffer> e : buffers.entrySet()) if (e.getKey().index() < index) e.getValue().skipped(e.getKey().index(), index);
            }
            for (Key k : List.copyOf(buffers.keySet())) if (k.index() < index - 2) drop(k);
            // at most MAX_HELD segments: a server can't make the client hold more than a few, whatever indices it sends
            while (buffers.size() >= MAX_HELD)
                buffers.keySet().stream().min(java.util.Comparator.comparingLong(Key::index)).ifPresent(this::drop);
        }
        buffers.computeIfAbsent(key, k -> new Buffer(budget, waiting)).put(offset, total, data);
    }

    private void drop(Key key) {
        Buffer b = buffers.remove(key);
        if (b != null) b.free();
    }

    /**
     * Render thread. A sleeping screen holds no push bytes: every buffer goes back to the shared budget at once, and
     * until it wakes chunks are dropped as they come.
     */
    public synchronized void setAsleep(boolean sleep) {
        asleep = sleep;
        if (sleep) {
            for (Key k : List.copyOf(buffers.keySet())) drop(k);
            newest = -1;
        }
    }

    /** Readers waiting for more of a segment right now (for tests). */
    private final java.util.concurrent.atomic.AtomicInteger waiting = new java.util.concurrent.atomic.AtomicInteger();

    int waiting() {
        return waiting.get();
    }

    /** Segments held right now (for tests and stats). */
    public synchronized int held() {
        return buffers.size();
    }

    /** The buffer for segment {@code index}: in {@code rendition} if there is one, else the one that came last. */
    /**
     * The segment in the rendition asked for, else in the one that arrived last for it. Deliberate: the server picks a
     * segment's rendition from the WANT it had when it started sending it (one segment ahead), so after a switch the
     * next segment has usually come in the old rendition already and won't come again. Buffers are per rendition, so
     * the two are never mixed; the decoder takes any of the feed's sizes (it was sized for the largest).
     */
    private synchronized Map.Entry<Key, Buffer> find(String rendition, long index) throws Skipped {
        Map.Entry<Key, Buffer> held = held(rendition, index);
        if (held == null) afterMiss.run();
        // under the same lock as the lookup: a segment that arrived (and was followed by the next) in between is
        // found, not taken for skipped
        if (held == null && newest > index) throw new Skipped(index, newest); // a later one is coming: this one won't
        return held;
    }

    /** Tests: runs in [find] after a miss, still holding the lock. */
    Runnable afterMiss = () -> { };

    private Map.Entry<Key, Buffer> held(String rendition, long index) {
        Key key = new Key(rendition, index);
        Buffer exact = buffers.get(key);
        if (exact != null) return Map.entry(key, exact);
        Map.Entry<Key, Buffer> last = null;
        for (Map.Entry<Key, Buffer> e : buffers.entrySet()) if (e.getKey().index() == index) last = e;
        return last;
    }

    /** A segment's frames and the rendition they really are in, so the player knows when it changes. */
    private record Tagged(IvfReader in, String rendition) implements FrameStream {
        @Override
        public Frame next() throws IOException {
            return in.next();
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    @Override
    public FrameStream open(String rendition, long index, long fileIndex) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        while (!closed) {
            Map.Entry<Key, Buffer> b = find(rendition, index); // throws Skipped if it won't come
            // the reader is made, and waits for more, outside the lock
            if (b != null) return new Tagged(new IvfReader(b.getValue().stream(waitMs)), b.getKey().rendition());
            if (System.nanoTime() > deadline) break;
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
        throw new IOException("no data for segment " + index);
    }

    @Override
    public synchronized void close() {
        closed = true;
        for (Key k : List.copyOf(buffers.keySet())) drop(k);
    }

    static final class Buffer {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition more = lock.newCondition();
        private final Budget budget;
        private byte[] data = new byte[0];
        private int filled, total = -1;
        private boolean freed;
        /** The segment it holds, if the server gave it up before its end, and the one it went on to; else -1. */
        private long skipped = -1, resumeAt = -1;

        private final java.util.concurrent.atomic.AtomicInteger waiting;

        Buffer(Budget budget, java.util.concurrent.atomic.AtomicInteger waiting) {
            this.budget = budget;
            this.waiting = waiting;
        }

        /** Gives the bytes back to the budget; readers still holding it see the end of what arrived. */
        void free() {
            lock.lock();
            try {
                if (freed) return;
                freed = true;
                budget.release(data.length);
                data = new byte[0];
                if (total < 0 || filled < total) total = 0; // a reader waiting for more gets an error, not a hang
                filled = 0;
                more.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /** The server went on past segment {@code index} (this one): a reader waiting for more stops at once. */
        void skipped(long index, long next) {
            lock.lock();
            try {
                if (total >= 0 && filled >= total) return; // whole: nothing missing
                skipped = index;
                resumeAt = next;
                more.signalAll();
            } finally {
                lock.unlock();
            }
        }

        int total() {
            lock.lock();
            try {
                return total;
            } finally {
                lock.unlock();
            }
        }

        /** Appends a chunk that continues the segment and agrees with its size; anything else changes nothing. */
        void put(int offset, int tot, byte[] d) {
            lock.lock();
            try {
                if (freed || offset != filled) return;
                if (tot >= 0 && ((total >= 0 && tot != total) || (long) offset + d.length > tot)) return;
                if (total >= 0 && (long) offset + d.length > total) return;
                if (data.length < offset + d.length) {
                    int size = Math.min(VideoMessage.MAX_SEGMENT, Math.max(offset + d.length, data.length * 2));
                    // while growing, the old and the new array both exist: reserve the new one whole, then give the
                    // old one back
                    if (!budget.tryReserve(size)) return; // over the client's budget: the segment stalls
                    byte[] old = data;
                    data = Arrays.copyOf(old, size);
                    budget.release(old.length);
                }
                System.arraycopy(d, 0, data, offset, d.length);
                filled += d.length;
                if (tot >= 0) total = tot;
                more.signalAll();
            } finally {
                lock.unlock();
            }
        }

        InputStream stream(long waitMs) {
            return new InputStream() {
                private int pos;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    java.util.Objects.checkFromIndexSize(off, len, b.length); // InputStream's contract: a bad range throws
                    if (len == 0) return 0; // nothing asked: not EOF, and nothing to wait for
                    lock.lock();
                    try {
                        while (pos >= filled) {
                            if (skipped >= 0) throw new Skipped(skipped, resumeAt); // kept through free(): terminal
                            if (freed) throw new IOException("segment dropped");
                            if (total >= 0 && pos >= total) return -1;
                            waiting.incrementAndGet();
                            boolean came;
                            try {
                                came = more.await(waitMs, TimeUnit.MILLISECONDS);
                            } finally {
                                waiting.decrementAndGet();
                            }
                            if (!came) throw new IOException("push stalled");
                        }
                        int n = Math.min(len, filled - pos);
                        System.arraycopy(data, pos, b, off, n);
                        pos += n;
                        return n;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    } finally {
                        lock.unlock();
                    }
                }
            };
        }
    }
}
