package com.sneakysoundclient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * A decoded track: 48 kHz mono 16-bit samples in one-second blocks, so it's never copied to grow. Every block counts
 * against one budget for all decoded audio ({@link #MAX_BYTES}) until the track is freed.
 */
final class Pcm {

    static final int BLOCK = AudioDecoder.RATE;
    /** Decoded audio held at once, all plays together: 128 MiB, about 23 minutes. */
    static final long MAX_BYTES = 128L << 20;
    private static final AtomicLong HELD = new AtomicLong();

    private final short[][] blocks;
    final int length;
    private final long bytes;
    private final AtomicBoolean freed = new AtomicBoolean();

    private Pcm(short[][] blocks, int length, long bytes) {
        this.blocks = blocks;
        this.length = length;
        this.bytes = bytes;
    }

    short get(int sample) {
        return blocks[sample / BLOCK][sample % BLOCK];
    }

    /** Gives its bytes back to the budget, once. */
    void free() {
        if (freed.compareAndSet(false, true)) HELD.addAndGet(-bytes);
    }

    /** Bytes of decoded audio held now. For tests. */
    static long held() {
        return HELD.get();
    }

    /** Collects samples as a decoder makes them; stops if {@code cancelled} says so or the budget is used up. */
    static final class Builder implements Resampler.Out {
        private final List<short[]> blocks = new ArrayList<>();
        private final BooleanSupplier cancelled;
        private short[] block;
        private int at = BLOCK;
        private long length;
        private long charged;
        private boolean done;

        Builder(BooleanSupplier cancelled) {
            this.cancelled = cancelled;
        }

        /** Stops the decode if nobody wants it any more: called for every page or read, sound or not. */
        void check() {
            if (cancelled.getAsBoolean()) throw new CancellationException();
        }

        @Override
        public void put(float sample) throws IOException {
            if (at == BLOCK) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                if (HELD.addAndGet(BLOCK * 2L) > MAX_BYTES) {
                    HELD.addAndGet(-BLOCK * 2L);
                    throw new IOException("too much decoded audio held already");
                }
                charged += BLOCK * 2L;
                block = new short[BLOCK];
                blocks.add(block);
                at = 0;
            }
            block[at++] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample)));
            length++;
        }

        long length() {
            return length;
        }

        Pcm finish() {
            done = true;
            return new Pcm(blocks.toArray(new short[0][]), (int) length, charged);
        }

        /** Decoding failed or was cancelled: what was charged goes back. */
        void abandon() {
            if (done) return;
            done = true;
            HELD.addAndGet(-charged);
            blocks.clear();
        }
    }
}
