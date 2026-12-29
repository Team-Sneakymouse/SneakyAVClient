package com.sneakyav.client.voice;

import java.util.TreeMap;

/**
 * Evens out one speaker's frames, which arrive unevenly, late, out of order or not at all. Playback asks for the next
 * 20 ms whenever it needs it. The delay starts at the least there is (two frames for a voice, as people answer each other; more for songs, where
 * only a gap would be noticed), grows when it runs dry and shrinks again when all is well.
 */
final class JitterBuffer {
    enum Kind {
        /** Play this frame. */
        FRAME,
        /** This frame is lost: {@code opus} is the one after, which holds a rough copy of it. */
        RECOVER,
        /** Lost or late: go on from what was heard last. */
        CONCEAL,
        /** Nothing to play. */
        SILENCE
    }

    record Next(Kind kind, byte[] opus) { }

    private static final Next CONCEAL = new Next(Kind.CONCEAL, null), SILENCE = new Next(Kind.SILENCE, null);
    static final long FRAME_NANOS = 20_000_000L, CALM_NANOS = 10_000_000_000L;
    static final int VOICE = 2, SOUND = 4, MOST = 8, MOST_WAITING = 50;
    /** Frames concealed in a row before it's silence: 100 ms. */
    static final int MOST_CONCEALED = 5;
    /** A number this far back isn't late: the speaker started over. */
    private static final int STARTED_OVER = 100;

    private final TreeMap<Integer, byte[]> waiting = new TreeMap<>();
    private int least = VOICE, target = VOICE;
    private boolean known, playing;
    private int next, concealed;
    private long firstAt, troubleAt;

    /** The least delay from here on, in frames. */
    void least(int frames) {
        least = frames;
        target = Math.max(target, frames);
    }

    void add(int seq, byte[] opus, long now) {
        if (known && seq < next) {
            if (next - seq < STARTED_OVER) return; // too late
            waiting.clear();
            known = playing = false;
        }
        if (waiting.isEmpty()) firstAt = now;
        waiting.put(seq, opus);
        if (waiting.size() > MOST_WAITING) waiting.pollFirstEntry();
    }

    Next next(long now) {
        if (!playing) {
            if (waiting.isEmpty() || waiting.size() < target && now - firstAt < target * FRAME_NANOS) return SILENCE;
            next = waiting.firstKey();
            known = playing = true;
            concealed = 0;
            troubleAt = now;
        }
        byte[] opus = waiting.remove(next);
        if (opus != null) {
            next++;
            concealed = 0;
            if (opus.length == 0) { // the talk ended
                playing = false;
                return SILENCE;
            }
            if (now - troubleAt > CALM_NANOS && target > least) {
                target--;
                troubleAt = now;
            }
            // more waits than is needed: skip one frame (but not the end), so the delay doesn't stay
            byte[] skip = waiting.size() > target + 2 ? waiting.get(next) : null;
            if (skip != null && skip.length > 0) waiting.remove(next++);
            return new Next(Kind.FRAME, opus);
        }
        if (++concealed > MOST_CONCEALED) {
            playing = false;
            return SILENCE;
        }
        if (waiting.isEmpty()) { // ran dry: wait for this same frame, which leaves more delay from here on
            if (concealed == 1) target = Math.min(MOST, target + 1);
            troubleAt = now;
            return CONCEAL;
        }
        int first = waiting.firstKey();
        if (first - next > MOST_CONCEALED) next = first - 1;
        next++;
        return first == next ? new Next(Kind.RECOVER, waiting.get(first)) : CONCEAL;
    }

    /** The delay it aims for, in frames. */
    int target() {
        return target;
    }
}
