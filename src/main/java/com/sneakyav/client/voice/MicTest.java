package com.sneakyav.client.voice;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Lets the player hear themselves as others would: a few seconds of their microphone, played back to them once. It stays
 * in this computer's memory, is never sent or saved, and is gone after it was played. Nothing they say while it runs goes
 * to other players.
 */
final class MicTest {
    enum State { OFF, RECORDING, PLAYING }

    /** How it came out, for the player. */
    enum Verdict {
        NOTHING("No voice heard. Is this the right microphone?"),
        QUIET("Too quiet: turn the microphone volume up."),
        GOOD("Sounds good."),
        LOUD("Too loud, it distorts: turn the microphone volume down.");

        final String text;

        Verdict(String text) {
            this.text = text;
        }
    }

    static final int FRAMES = 5 * 50;

    private State state = State.OFF;
    private final List<short[]> frames = new ArrayList<>();
    private Verdict verdict;

    synchronized void start() {
        frames.clear();
        verdict = null;
        state = State.RECORDING;
    }

    synchronized void stop() {
        frames.clear();
        state = State.OFF;
    }

    synchronized State state() {
        return state;
    }

    /** Of the last test, or null before one is done. */
    synchronized Verdict verdict() {
        return verdict;
    }

    /** From 0 to 1, how much is recorded. */
    synchronized float progress() {
        return state == State.RECORDING ? frames.size() / (float) FRAMES : state == State.PLAYING ? 1 : 0;
    }

    /** The recording, handed over once it is full (from then on it's {@link State#PLAYING}); else null. */
    synchronized List<short[]> record(short[] frame) {
        if (state != State.RECORDING) return null;
        frames.add(frame.clone());
        if (frames.size() < FRAMES) return null;
        List<short[]> all = List.copyOf(frames);
        frames.clear();
        verdict = judge(all);
        state = State.PLAYING;
        return all;
    }

    synchronized void played() {
        if (state == State.PLAYING) state = State.OFF;
    }

    /** By the loud parts, which are the speech, whatever was said in between. */
    static Verdict judge(List<short[]> frames) {
        float[] levels = new float[frames.size()];
        int clipped = 0;
        for (int i = 0; i < levels.length; i++) {
            levels[i] = Level.of(frames.get(i));
            if (Level.peak(frames.get(i)) > -0.3f) clipped++;
        }
        Arrays.sort(levels);
        float speech = levels[levels.length * 9 / 10];
        if (speech < -50) return Verdict.NOTHING;
        if (clipped > levels.length / 25) return Verdict.LOUD;
        return speech < -32 ? Verdict.QUIET : Verdict.GOOD;
    }
}
