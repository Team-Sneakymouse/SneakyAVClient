package com.sneakyav.client.video.media;

import com.sneakyav.client.video.decode.VideoDecoder;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Plays one feed on one screen, on the server's clock ({@link Schedule}).
 * <ul>
 *   <li>Join or seek: open the segment holding the frame due now, decode from its keyframe and drop frames up to
 *       that frame, if that catches up within the decode budget before the segment ends (the frame is in its first
 *       third); else start at the next segment's keyframe when it is due.</li>
 *   <li>More than {@code maxLagFrames} behind: skip to the next segment's start (never decode the same segment from
 *       its keyframe again). Skip, don't lag.</li>
 *   <li>Decode work: at most {@link DecodeBudget#PER_SCREEN_FACTOR} times the frame rate in decoded frames per second
 *       (catch-up included), and within {@link DecodeBudget#ALL} for all screens; hidden frames count, frames shown
 *       again don't. Every unit must give exactly one picture (what the bitstream check promises).</li>
 *   <li>A rendition change (LOD) takes effect at the next segment, which starts with a keyframe.</li>
 *   <li>Rendition {@code null} pauses decoding (screen off screen or too far).</li>
 * </ul>
 * Decoding runs on this player's own thread, but only while holding a permit of the shared decode pool, so N screens
 * use at most K cores. Decoded frames go into a 3-buffer pool; the render thread takes the newest one that is due
 * ({@link #take}) and gives it back ({@link #release}).
 *
 * <p>Memory: the player owns its frame buffers and its decoder, and the share of the memory budget reserved for them
 * ({@link Limits#decodeNeeded}). All three go together, once, when the decode thread has ended: the budget is never
 * given back while a buffer or decoder still exists. {@link #close} doesn't wait for that.
 *
 * <p>Clock corrections: if the server clock moves back (a better PING sample), frames already decoded or being waited
 * for can lie far in the future. A frame more than {@code aheadFrames + maxLagFrames} ahead of the clock counts as
 * stale: the render thread hands such frames back instead of holding them, and the decode thread, which only ever
 * waits in steps of at most 50 ms, sees the jump and joins again at the frame due now.
 *
 * <p>Transport failure: a segment counts as failed unless it decodes to its end. After {@value #TRANSPORT_FAILURES}
 * failed segments in a row (at any time) the player reports it once. An origin that is busy (HTTP 503) isn't a
 * failure: the player waits as long as it asks.
 */
public final class StreamPlayer implements AutoCloseable {
    /** Consecutive failures to open a segment after which the transport counts as failed (at any time). */
    static final int TRANSPORT_FAILURES = 3;
    /** Frame buffers per player. */
    public static final int BUFFERS = 3;

    private final Schedule schedule;
    private final SegmentSource source;
    private final LongSupplier serverNow;
    private final BooleanSupplier clockReady;
    private final Semaphore pool;
    private final Supplier<String> rendition;
    private final Supplier<VideoDecoder> decoders;
    private final Runnable onTransportFailure;
    private final int aheadFrames, maxLagFrames;
    /** Largest picture accepted (the manifest's largest rendition): what the screen reserved memory for. */
    private final int maxWidth, maxHeight;
    private final Thread thread;
    private volatile boolean running = true;
    private final DecodeBudget budget;

    private final ArrayBlockingQueue<FrameBuffer> free = new ArrayBlockingQueue<>(BUFFERS);
    private final ArrayBlockingQueue<FrameBuffer> ready = new ArrayBlockingQueue<>(BUFFERS);
    /** Every buffer this player made, wherever it is now: all are freed once, when the decode thread has ended. */
    private final List<FrameBuffer> all;
    private final Budget memory;
    private final long reserved;
    /** Guarded by this: close() ran; the decode thread has ended; everything was freed. */
    private boolean closed, threadDone, freed;

    public final AtomicLong decoded = new AtomicLong(), presented = new AtomicLong(), dropped = new AtomicLong(),
            seeks = new AtomicLong(), skips = new AtomicLong(), decodeNanos = new AtomicLong(), late = new AtomicLong(), errors = new AtomicLong(),
            busy = new AtomicLong(), paced = new AtomicLong();
    public final long createdNanos = System.nanoTime();
    public volatile long firstFrameNanos = -1;
    public volatile String lastError;
    public volatile boolean ended;

    /**
     * @param clockReady false until the server clock is known: nothing is scheduled on a guessed clock (a late joiner
     *                   would otherwise pick the wrong segment, or decide a finite feed has ended)
     */
    public StreamPlayer(Schedule schedule, SegmentSource source, LongSupplier serverNow, BooleanSupplier clockReady, Semaphore pool,
                        Supplier<String> rendition, Supplier<VideoDecoder> decoders, Runnable onTransportFailure,
                        int aheadFrames, int maxLagFrames, String name) {
        this(schedule, source, serverNow, clockReady, pool, rendition, decoders, onTransportFailure, aheadFrames, maxLagFrames,
                name, 4096, 2304, null, 0);
    }

    /**
     * @param memory   budget {@code reserved} bytes were taken from for this player; given back when everything it
     *                 allocated is freed (null: nothing reserved)
     */
    public StreamPlayer(Schedule schedule, SegmentSource source, LongSupplier serverNow, BooleanSupplier clockReady, Semaphore pool,
                        Supplier<String> rendition, Supplier<VideoDecoder> decoders, Runnable onTransportFailure,
                        int aheadFrames, int maxLagFrames, String name, int maxWidth, int maxHeight, Budget memory, long reserved) {
        this.memory = memory;
        this.reserved = reserved;
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;
        this.schedule = schedule;
        this.source = source;
        this.serverNow = serverNow;
        this.clockReady = clockReady;
        this.pool = pool;
        this.rendition = rendition;
        this.decoders = decoders;
        this.onTransportFailure = onTransportFailure;
        this.aheadFrames = aheadFrames;
        this.maxLagFrames = maxLagFrames;
        this.budget = DecodeBudget.forScreen(schedule.fps());
        List<FrameBuffer> made = new java.util.ArrayList<>();
        for (int i = 0; i < BUFFERS; i++) made.add(new FrameBuffer());
        all = List.copyOf(made);
        free.addAll(all);
        thread = Thread.ofPlatform().daemon().name("sneakyav-video-" + name).start(this::run);
    }

    /** Frame due now. */
    public long targetFrame() {
        return schedule.frameAt(serverNow.getAsLong());
    }

    /** The frame to work towards: the one due now, or frame 0 when the start is less than 2 s away. */
    private long effectiveTarget() {
        long target = targetFrame();
        if (target < 0 && schedule.dueNanos(0) - serverNow.getAsLong() < 2_000_000_000L) target = 0;
        return target;
    }

    /** True if {@code frame} is so far ahead of the clock that the clock must have been corrected back. */
    private boolean stale(long frame) {
        return frame > effectiveTarget() + aheadFrames + maxLagFrames;
    }

    /** The rendition the segment being decoded came in (push may give another than was asked for), for STATUS. */
    public volatile String segmentRendition;

    private String came(FrameStream stream, String asked) {
        String r = stream.rendition() != null ? stream.rendition() : asked;
        segmentRendition = r;
        return r;
    }

    /** Pictures the open segment has given; a segment that ends with none failed. Player thread only. */
    private int segPictures;
    private long lastOpen;

    /**
     * Opens a segment at least a quarter of a segment's play time after the last one (10 to 100 ms): at most 10
     * requests a second per screen, however fast segments end. (A segment that ends without pictures fails, and
     * failures back off further.)
     */
    private FrameStream open(String r, long seg) throws IOException, InterruptedException {
        long quarter = (schedule.dueNanos(schedule.segFrames()) - schedule.dueNanos(0)) / 4;
        long gap = Math.max(10_000_000L, Math.min(100_000_000L, quarter));
        long wait = lastOpen + gap - System.nanoTime();
        if (lastOpen != 0 && wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
        lastOpen = System.nanoTime();
        return source.open(r, seg, schedule.fileIndex(seg));
    }

    private void run() {
        VideoDecoder dec = null;
        FrameStream stream = null;
        String decoding = null; // the rendition the decoder was last fed: what segments came in, not what was asked
        long seg = -1, wanted = -1;
        long nextStart = -1; // a later segment picked to (re)join at, not opened yet: kept until its start is near
        boolean continuing = false; // nextStart is the segment after one that decoded to its end
        boolean catchingUp = false; // decoding the frames before the target, none shown yet
        long skippedUpTo = -1; // the latest segment the source said won't come (push): joins go after it
        int failures = 0; // segments in a row that didn't decode to their end
        boolean failureReported = false;
        long endedTarget = 0; // the frame due when the feed was found ended
        int segRead = 0; // frames read from the open segment
        try {
            while (running) {
                FrameBuffer fb = null;
                try {
                    String r = rendition.get();
                    if (!clockReady.getAsBoolean()) r = null;
                    long target = effectiveTarget(); // a start within 2 s: get frame 0 ready now, so it shows on time
                    // ended stays ended while the clock only moves on; any correction back into the feed plays again
                    if (ended && target < endedTarget) ended = false;
                    if (ended) endedTarget = Math.max(endedTarget, target);
                    if (r == null || target < 0 || ended) {
                        if (stream != null) {
                            stream.close();
                            stream = null;
                        }
                        Thread.sleep(50);
                        continue;
                    }
                    // (re)join: at the start, when too far behind, or when the clock was corrected back so far that
                    // what we were about to decode is no longer near. At the segment holding the target if decoding
                    // up to it fits the budget before that segment ends; else, and when behind in the segment being
                    // decoded, at the next segment's start. A later segment picked so is opened once, when its start
                    // is near enough not to count as stale, and never given up for an earlier one while it is still
                    // the next: so it is fetched once, and nothing holds an origin response idle meanwhile
                    // catching up, the frames before the frame due now are decoded unseen (wanted follows the clock),
                    // given up only once the budget can't reach the clock before the segment ends; after, a lag of
                    // more than maxLagFrames is behind
                    if (catchingUp) wanted = Math.max(wanted, target);
                    boolean behind = stream != null && (catchingUp
                            ? !reachable(schedule.firstFrame(seg) + segRead, target, schedule.firstFrame(seg) + schedule.segFrames())
                            : wanted < target - maxLagFrames);
                    if (stream == null || behind || wanted > target + aheadFrames + maxLagFrames) {
                        if (stream != null) stream.close();
                        stream = null;
                        long now = schedule.segmentOf(target), s = now, nextOf = nextStart;
                        if (nextStart == now || nextStart == now + 1) s = nextStart;
                        else if ((behind && s == seg) || catchUpTooLong(target - schedule.firstFrame(s))) s++;
                        if (s <= skippedUpTo) s = skippedUpTo + 1; // opened once it is near, like any later join
                        nextStart = -1;
                        if (schedule.ended(s)) {
                            seg = s;
                            ended = true;
                            endedTarget = target;
                            continue;
                        }
                        if (stale(schedule.firstFrame(s))) { // not near yet: wait for the clock, check again
                            nextStart = s;
                            Thread.sleep(20);
                            continue;
                        }
                        seg = s;
                        stream = open(r, seg);
                        segRead = 0;
                        segPictures = 0;
                        String came = came(stream, r);
                        boolean next = continuing && s == nextOf;
                        continuing = false;
                        // the decoder starts clean, except going on to the next segment in the same rendition
                        if (dec == null) dec = decoders.get();
                        else if (!next || !came.equals(decoding)) dec.flush();
                        decoding = came;
                        // due now: after the open, which can take a while (an HTTP fetch), not before it
                        long dueNow = effectiveTarget();
                        if (!next) { // a join: frames before the one due now are decoded unseen
                            wanted = Math.max(dueNow, schedule.firstFrame(seg));
                            catchingUp = wanted > schedule.firstFrame(seg);
                            seeks.incrementAndGet();
                        } else if (dueNow - schedule.firstFrame(seg) > maxLagFrames) {
                            // going on, but the open took longer than late frames may show: catch up in this
                            // segment (its decoder state kept) rather than give it up for lagging
                            wanted = dueNow;
                            catchingUp = true;
                        } // going on in time: the next frame shows as before (late ones too, within maxLagFrames)
                    }
                    FrameStream.Frame f = stream.next();
                    if (f == null) { // the segment decoded to its end: the transport works. Next segment; a rendition change happens here
                        if (segRead < schedule.segFrames() && !lastFile(seg))
                            throw new IOException("segment " + seg + " ended after " + segRead + " of " + schedule.segFrames() + " frames");
                        if (segPictures == 0) throw new IOException("segment " + seg + " gave no pictures");
                        failures = 0;
                        stream.close();
                        stream = null;
                        // the next segment, through the join above like any other: opened once its start is near
                        // (a short last file ends early, and its next segment's start is then further off)
                        nextStart = seg + 1;
                        continuing = true;
                        continue;
                    }
                    segRead++;
                    // only the bitstream our packager makes reaches the decoder; a segment's one sequence header is
                    // admitted on its own first: only a stream this decoder was sized for gets in
                    Bitstream.Unit unit = Bitstream.check(f.data(), f.index() == 0);
                    if (unit.sequenceHeader() != null) {
                        String refused = dec.admit(unit.sequenceHeader());
                        if (refused != null) throw new IOException(refused);
                    }
                    if (f.index() >= schedule.segFrames()) throw new IOException("segment " + seg + " has more than " + schedule.segFrames() + " frames");
                    long frame = schedule.firstFrame(seg) + f.index();
                    boolean show = frame >= wanted;
                    if (show) { // decode at most aheadFrames ahead of the clock; every wait is short and checks the clock again
                        long due = schedule.dueNanos(frame - aheadFrames), wait;
                        while ((wait = due - serverNow.getAsLong()) > 0 && !stale(frame))
                            Thread.sleep(Math.min(50, wait / 1_000_000), (int) (wait < 50_000_000 ? wait % 1_000_000 : 0));
                        while (fb == null && !stale(frame)) fb = free.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (fb == null) { // the clock went back: join again at the frame due now
                            stream.close();
                            stream = null;
                            continue;
                        }
                    }
                    pace(unit.frames());
                    FrameBuffer target0 = fb;
                    boolean[] got = new boolean[1];
                    int[] pictures = new int[1];
                    pool.acquire();
                    long t0 = System.nanoTime();
                    try {
                        dec.decode(f.data(), pic -> {
                            segPictures++;
                            if (++pictures[0] > 1) throw new IllegalStateException("a unit gave more than one picture");
                            if (pic.width() > maxWidth || pic.height() > maxHeight
                                    || pic.strideY() > Limits.maxStride(maxWidth) || pic.strideUV() > Limits.maxStride((maxWidth + 1) / 2))
                                throw new IllegalStateException("picture " + pic.width() + "x" + pic.height() + " is larger than the feed's "
                                        + maxWidth + "x" + maxHeight);
                            if (target0 != null) {
                                target0.copyFrom(pic);
                                got[0] = true;
                            }
                        });
                    } finally {
                        decodeNanos.addAndGet(System.nanoTime() - t0);
                        pool.release();
                    }
                    decoded.incrementAndGet();
                    if (pictures[0] != 1) throw new IOException("segment " + seg + " frame " + f.index() + " gave no picture");
                    if (fb != null && got[0] && fb.filled()) {
                        fb.frame = frame;
                        if (serverNow.getAsLong() > schedule.dueNanos(frame + 1)) late.incrementAndGet();
                        FrameBuffer queued = fb;
                        fb = null; // the ready queue owns it now
                        ready.put(queued);
                        wanted = frame + 1;
                        catchingUp = false;
                    } else {
                        dropped.incrementAndGet(); // not shown, or the decoder gave no picture for it
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (SegmentSource.Skipped e) { // the server went on to a later segment: join there, not a failure
                    skippedUpTo = Math.max(skippedUpTo, e.resumeAt - 1); // straight to what the server sends now
                    skips.incrementAndGet();
                    continuing = false;
                    try {
                        if (stream != null) stream.close();
                    } catch (IOException ignored) {
                    }
                    stream = null;
                } catch (SegmentSource.Busy e) { // the origin is loaded: wait as asked, not a failure
                    busy.incrementAndGet();
                    stream = null;
                    try {
                        Thread.sleep(e.retryAfterMs);
                    } catch (InterruptedException ie) {
                        break;
                    }
                } catch (IOException | RuntimeException e) {
                    errors.incrementAndGet();
                    lastError = e.toString();
                    // a decoder that refused input (or saw a broken stream) may hold state from it: start a fresh one
                    if (dec != null) {
                        try {
                            dec.close();
                        } catch (RuntimeException ignored) {
                        }
                        dec = null;
                    }
                    if (++failures >= TRANSPORT_FAILURES && !failureReported) {
                        failureReported = true;
                        onTransportFailure.run();
                    }
                    try {
                        if (stream != null) stream.close();
                    } catch (IOException ignored) {
                    }
                    stream = null;
                    try {
                        Thread.sleep(Math.min(2000, 100L << Math.min(failures, 4)));
                    } catch (InterruptedException ie) {
                        break;
                    }
                } finally {
                    if (fb != null) free.add(fb); // taken but not queued: back to the pool, never lost
                }
            }
        } finally {
            // each step on its own: whatever fails, exited() runs and the reservation is given back
            try {
                if (stream != null) stream.close();
            } catch (Throwable ignored) {
            }
            try {
                if (dec != null) dec.close();
            } catch (Throwable ignored) {
            }
            exited();
        }
    }

    /**
     * True if decoding from frame {@code pos} at the budget's rate reaches the clock (now at {@code target}, moving at
     * the frame rate) before frame {@code end}: they meet at target + (target - pos) / (factor - 1).
     */
    private static boolean reachable(long pos, long target, long end) {
        if (pos >= target) return true;
        double f = DecodeBudget.PER_SCREEN_FACTOR;
        return target + (target - pos) / (f - 1) <= end;
    }

    /**
     * Whether decoding from a segment's keyframe to its frame {@code into} can't catch up with the clock before the
     * segment ends, at {@link DecodeBudget#PER_SCREEN_FACTOR} times the frame rate: then the next segment it is.
     */
    private boolean catchUpTooLong(long into) {
        double f = DecodeBudget.PER_SCREEN_FACTOR;
        return into * f / (f - 1) > schedule.segFrames();
    }

    /** Waits until this screen's and everyone's decode budget have {@code frames} decoded frames. */
    private void pace(int frames) throws InterruptedException {
        if (frames == 0) return; // a frame shown again: nothing to decode
        for (DecodeBudget b : new DecodeBudget[]{budget, DecodeBudget.ALL}) {
            long wait;
            boolean counted = false;
            while ((wait = b.take(frames, System.nanoTime())) > 0) {
                if (!counted) paced.incrementAndGet();
                counted = true;
                Thread.sleep(Math.min(50, wait / 1_000_000), (int) (wait < 50_000_000 ? wait % 1_000_000 : 0));
            }
        }
    }

    /** The feed's last file may be shorter than a full segment; every other one must have them all. */
    private boolean lastFile(long seg) {
        return !schedule.live() && schedule.segments() > 0 && schedule.fileIndex(seg) == schedule.segments() - 1;
    }

    /**
     * The decode thread is done (its decoder closed). Whichever of this and {@link #close} comes second frees: both
     * record what they know under the same lock, so neither can miss the other.
     */
    private synchronized void exited() {
        threadDone = true;
        if (closed) freeAll();
    }

    private synchronized void freeAll() {
        if (freed) return;
        freed = true;
        for (FrameBuffer f : all) f.close();
        free.clear();
        ready.clear();
        if (memory != null && reserved > 0) memory.release(reserved);
    }

    /** Native bytes in this player's frame buffers right now. */
    public long bufferBytes() {
        long n = 0;
        for (FrameBuffer f : all) n += f.bytes();
        return n;
    }

    /**
     * Render thread: the newest decoded frame that is due, or null if nothing new. Older ready frames are skipped
     * (counted as dropped). Call {@link #release} after uploading it.
     */
    public FrameBuffer take() {
        long target = targetFrame();
        FrameBuffer best = null;
        while (true) {
            FrameBuffer f = ready.peek();
            if (f != null && stale(f.frame)) { // decoded before the clock went back: hand it back, never hold it
                ready.poll();
                dropped.incrementAndGet();
                free.add(f);
                continue;
            }
            if (f == null || f.frame > target) break;
            ready.poll();
            if (best != null) {
                dropped.incrementAndGet();
                free.add(best);
            }
            best = f;
        }
        if (best != null) {
            presented.incrementAndGet();
            if (firstFrameNanos < 0) firstFrameNanos = System.nanoTime();
        }
        return best;
    }

    public void release(FrameBuffer f) {
        free.add(f);
    }

    /**
     * Stops decoding without waiting: the decode thread is interrupted (reads, waits and sleeps end on interrupt; an
     * HTTP read ends at the latest when its stall watchdog fires) and frees its buffers, decoder and reservation when
     * it ends. The source belongs to the caller. Screens close their player after giving back any buffer they took,
     * so no buffer is out being uploaded.
     */
    @Override
    public void close() {
        running = false;
        thread.interrupt();
        synchronized (this) {
            closed = true;
            if (threadDone) freeAll();
        }
    }

    /** For tests: waits for the decode thread to end. */
    boolean awaitExit(long ms) throws InterruptedException {
        thread.join(ms);
        return !thread.isAlive();
    }

    /** For tests: true once every buffer was freed. */
    synchronized boolean buffersFreed() {
        return freed;
    }
}
