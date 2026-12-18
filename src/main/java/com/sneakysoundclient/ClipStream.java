package com.sneakysoundclient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * A voice's samples along its timeline (its clip, then its loop over and over), decoded a little ahead of where the
 * engine is, on a thread of its own. It holds {@link #RING} samples, whatever the track's length. An index is a sample
 * on the timeline; it only ever goes forward. Samples the engine has gone past already are decoded and dropped, so a
 * voice that starts in the middle of a track catches up by itself.
 *
 * <p>The decoder can't seek, so each time round a loop decodes from the file's start; a loop up to {@link #KEPT} long is
 * decoded once and kept.
 */
final class ClipStream implements AutoCloseable {

    /** Two seconds. */
    static final int RING = 2 * AudioDecoder.RATE;
    static final int KEPT = 10 * AudioDecoder.RATE;
    private static final int BLOCK = 960;
    /**
     * Every stream decodes on one of these, so however fast a server starts and stops voices there are never more
     * threads than voices: the rest wait for one that's closed to get out.
     */
    private static final ThreadPoolExecutor DECODERS = new ThreadPoolExecutor(VoiceEngine.MAX_VOICES, VoiceEngine.MAX_VOICES,
            10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
                Thread thread = new Thread(task, "SneakySoundClient voice decoder");
                thread.setDaemon(true);
                return thread;
            });

    static {
        DECODERS.allowCoreThreadTimeOut(true);
    }

    /** Where the file is, held in the cache from {@link #open} until {@link #close}. */
    interface Source extends AutoCloseable {
        /** Null if it isn't there. */
        Path open();

        @Override
        void close();
    }

    /** The file wasn't there. */
    static final class NoFile extends IOException {
        NoFile() {
            super("the file isn't in the cache");
        }
    }

    /** Ends a decode that has given all that was wanted. */
    private static final class Enough extends IOException {
        Enough() {
            super(null, null);
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    private final VoiceOps.Play play;
    private final Source source;
    private final long from;
    // all guarded by this
    private final short[] ring = new short[RING];
    /** The oldest sample kept: those before it are gone, or never wanted. */
    private long base;
    /** After the newest. */
    private long end;
    private boolean over;
    private IOException failure;
    private volatile boolean closed;

    ClipStream(VoiceOps.Play play, Source source, long from) {
        this.play = play;
        this.source = source;
        this.from = Math.max(0, from);
        base = this.from;
        end = this.from;
    }

    ClipStream begin() {
        DECODERS.execute(this::run);
        return this;
    }

    /** Decodes until the timeline ends or it's closed. Tests call it on a thread of theirs. */
    void run() {
        if (closed) return;
        try (source) {
            Path file = source.open();
            if (file == null) throw new NoFile();
            long at = from;
            short[] loop = null;
            while (!closed) {
                int position = play.position(at);
                if (position < 0) break;
                int left = play.length() - position;
                if (loop == null && position == play.loopFrom() && left <= KEPT) {
                    short[] kept = new short[left];
                    decode(file, position, (samples, offset, n) -> System.arraycopy(samples, 0, kept, offset, n));
                    loop = kept;
                }
                if (loop != null && position >= play.loopFrom()) {
                    write(at, loop, position - play.loopFrom(), left);
                } else {
                    long start = at;
                    decode(file, position, (samples, offset, n) -> write(start + offset, samples, 0, n));
                }
                at += left;
            }
            end(null);
        } catch (CancellationException e) {
            end(null);
        } catch (IOException e) {
            end(e);
        } catch (RuntimeException | Error e) {
            // JOrbis on a broken file, or no memory: this voice only
            end(new IOException(e.toString()));
        }
    }

    private synchronized void end(IOException cause) {
        over = true;
        failure = cause;
    }

    private interface Blocks {
        /** {@code n} samples, the first {@code offset} past where the decode was to start. */
        void take(short[] samples, int offset, int n);
    }

    /** The clip as played from {@code position} to its end: at its pitch, cut or filled up with silence to its length. */
    private void decode(Path file, int position, Blocks blocks) throws IOException {
        Clip clip = new Clip(position, blocks);
        Resampler pitch = play.rate() == AudioDecoder.RATE ? null : new Resampler(play.rate(), AudioDecoder.RATE);
        try {
            AudioDecoder.decode(file, AudioDecoder.MAX_SECONDS, new AudioDecoder.Sink() {
                private final float[] block = new float[BLOCK];
                private int filled;

                @Override
                public void put(float sample) throws IOException {
                    if (pitch == null) {
                        clip.put(sample);
                        return;
                    }
                    // as the server: each 48 kHz sample is a whole number before the pitch is applied
                    block[filled++] = whole(sample);
                    if (filled < BLOCK) return;
                    filled = 0;
                    pitch.push(block, BLOCK, clip);
                }

                @Override
                public void check() {
                    if (closed) throw new CancellationException();
                }
            });
            if (pitch != null) pitch.finish(clip);
            if (clip.seen == 0) throw new IOException("no audio in it");
            while (true) clip.put(0f);
        } catch (Enough e) {
            clip.flush();
        }
    }

    private static short whole(float sample) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample)));
    }

    private final class Clip implements Resampler.Out {
        private final int position;
        private final Blocks blocks;
        private final short[] block = new short[BLOCK];
        private int filled;
        private int given;
        private int seen;

        Clip(int position, Blocks blocks) {
            this.position = position;
            this.blocks = blocks;
        }

        @Override
        public void put(float sample) throws IOException {
            if (seen % BLOCK == 0 && closed) throw new CancellationException(); // also while it only skips or pads
            if (seen >= play.length()) throw new Enough();
            if (seen++ < position) return;
            block[filled++] = whole(sample);
            if (filled == BLOCK) flush();
        }

        void flush() {
            blocks.take(block, given, filled);
            given += filled;
            filled = 0;
        }
    }

    /** Puts {@code n} samples at {@code at}, waiting for room. What the engine has gone past is dropped. */
    private synchronized void write(long at, short[] samples, int offset, int n) {
        while (n > 0) {
            if (closed) throw new CancellationException();
            if (end < base) {
                int skip = (int) Math.min(n, base - end);
                end += skip;
                offset += skip;
                n -= skip;
                continue;
            }
            int room = (int) (RING - (end - base));
            if (room == 0) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    throw new CancellationException();
                }
                continue;
            }
            int start = (int) (end % RING);
            int part = Math.min(Math.min(room, n), RING - start);
            System.arraycopy(samples, offset, ring, start, part);
            end += part;
            offset += part;
            n -= part;
        }
    }

    /** Nothing before {@code index} is wanted any more. */
    synchronized void advance(long index) {
        if (index <= base) return;
        base = index;
        notifyAll();
    }

    /** Whether the {@code n} samples from {@code index} are there, or all there will ever be. */
    synchronized boolean ready(long index, int n) {
        return over || end >= index + n;
    }

    /** Whether the timeline ends at or before {@code index}. */
    synchronized boolean endsBy(long index) {
        return over && index >= end;
    }

    /** Why it couldn't be decoded, or null. */
    synchronized IOException failure() {
        return failure;
    }

    /** The samples from {@code index}, with silence before the timeline starts and where they aren't there. How many were. */
    synchronized int read(long index, short[] out, int n) {
        int had = 0;
        for (int i = 0; i < n; i++) {
            long at = index + i;
            boolean here = at >= base && at < end;
            out[i] = here ? ring[(int) (at % RING)] : 0;
            if (here || at < 0) had++;
        }
        return had;
    }

    @Override
    public void close() {
        closed = true;
        synchronized (this) {
            notifyAll();
        }
    }
}
