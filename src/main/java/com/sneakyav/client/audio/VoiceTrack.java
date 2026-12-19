package com.sneakyav.client.audio;

/**
 * One voice's sound, block by block: reads its {@link ClipStream} in time with the server's clock and applies volume,
 * level and fades to each sample. Times are device frames (48,000 a second, the frame a sample is heard on). One thread.
 *
 * <p>The sound card's clock and the server's drift apart by up to some ms a minute. Once they're {@link #DRIFT} off, the
 * voice plays 0.2% faster or slower until it's right again, which nobody hears; further than {@link #JUMP} off (a
 * computer that slept, a late block), it skips ahead, or waits in silence.
 */
final class VoiceTrack {

    static final int BLOCK = 960;
    /** 5 ms, corrected to within 1 ms. */
    static final int DRIFT = 240;
    private static final int RIGHT = 48;
    /** 100 ms. */
    static final int JUMP = 4800;
    /** Samples more or fewer in a block while it corrects a drift. */
    private static final int NUDGE = 2;

    private final ClipStream stream;
    private final short[] samples = new short[BLOCK + NUDGE];
    private final long fadeInAt;
    private final int fadeIn;
    private long fadeOutAt = Long.MAX_VALUE;
    private int fadeOut;
    private float level;
    private float levelTarget;
    private float levelStep;
    /** The last block's volume; below 0 before the first. */
    private float volume = -1f;
    private long next;
    private boolean begun;
    private boolean correcting;
    private int missing;

    VoiceTrack(ClipStream stream, float level, long startAt, int fadeInFrames) {
        this.stream = stream;
        this.level = level;
        levelTarget = level;
        fadeInAt = startAt;
        fadeIn = fadeInFrames;
    }

    void level(float target, int rampFrames) {
        levelTarget = target;
        levelStep = rampFrames <= 0 ? Float.MAX_VALUE : Math.abs(target - level) / rampFrames;
    }

    /** Ends it from {@code at} on. The first such end stands unless a new one is sooner. */
    void stop(long at, int fadeFrames) {
        if (at + fadeFrames >= end()) return;
        fadeOutAt = at;
        fadeOut = fadeFrames;
    }

    /** The frame it's silent from. */
    private long end() {
        return fadeOutAt == Long.MAX_VALUE ? Long.MAX_VALUE : fadeOutAt + fadeOut;
    }

    /** Samples in a row that weren't decoded in time. */
    int missing() {
        return missing;
    }

    /**
     * The block heard from frame {@code at} on, where the timeline should be at {@code index}. False, with nothing in
     * {@code out}, once the voice is over.
     */
    boolean fill(float[] out, long at, long index, float newVolume) {
        if (at >= end() || begun && stream.endsBy(next)) return false;
        long off = index - next;
        if (!begun || off > JUMP) {
            next = index;
            off = 0;
            begun = true;
        }
        if (off < -JUMP) {
            java.util.Arrays.fill(out, 0, BLOCK, 0f); // ahead of time: wait for it
            return true;
        }
        correcting = Math.abs(off) > (correcting ? RIGHT : DRIFT);
        int take = BLOCK + (correcting ? (off > 0 ? NUDGE : -NUDGE) : 0);
        int had = stream.read(next, samples, take);
        missing = had == take || stream.endsBy(next + had) ? 0 : missing + take - had;
        next += take;
        stream.advance(next);
        if (volume < 0) volume = newVolume;
        float volumeStep = (newVolume - volume) / BLOCK;
        for (int i = 0; i < BLOCK; i++) {
            float sample;
            if (take == BLOCK) {
                sample = samples[i];
            } else {
                float where = (float) i * take / BLOCK;
                int whole = (int) where;
                float part = where - whole;
                sample = samples[whole] * (1 - part) + samples[Math.min(whole + 1, take - 1)] * part;
            }
            if (level != levelTarget) {
                level = level < levelTarget ? Math.min(levelTarget, level + levelStep) : Math.max(levelTarget, level - levelStep);
            }
            out[i] = sample / 32768f * (volume + volumeStep * i) * level * fade(at + i);
        }
        volume = newVolume;
        return true;
    }

    private float fade(long at) {
        float gain = 1f;
        if (at < fadeInAt) return 0f;
        if (at < fadeInAt + fadeIn) gain = (float) (at - fadeInAt) / fadeIn;
        if (at >= end()) return 0f;
        if (at > fadeOutAt) gain *= 1f - (float) (at - fadeOutAt) / fadeOut;
        return gain;
    }
}
