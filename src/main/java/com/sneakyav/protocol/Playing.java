package com.sneakyav.protocol;

import com.sneakyav.protocol.ModelFile.Loop;

/**
 * One animation being played, and how it goes on by itself. The server runs the same steps and says something only when
 * the real one does anything else, so an animal that idles or walks on costs nothing.
 *
 * <p>ModelEngine moves on every tick, and one that has passed its end takes a tick of its own to start over ("pauses"). So a
 * loop takes a tick longer than it should and stands still for that one. Here it takes as long, but evenly.
 */
public final class Playing {
    public enum Phase {IN, PLAY, OUT, GONE}

    public static final float TICK = 0.05F;

    public final int animation;
    public Phase phase;
    /** In the animation, in seconds. */
    public float time;
    public float speed;
    /** How far in or out it is, 0 to 1, and how many seconds that takes. */
    public float in, out, inSeconds, outSeconds;
    /** While it has a say, others don't, where both move the same. */
    public boolean overrides, pauses;

    public Playing(int animation) {
        this.animation = animation;
    }

    public Playing copy() {
        Playing copy = new Playing(animation);
        copy.phase = phase;
        copy.time = time;
        copy.speed = speed;
        copy.in = in;
        copy.out = out;
        copy.inSeconds = inSeconds;
        copy.outSeconds = outSeconds;
        copy.overrides = overrides;
        copy.pauses = pauses;
        return copy;
    }

    public void advance(float seconds, Loop loop, float length) {
        if (phase == Phase.IN) {
            float left = inSeconds * (1 - in);
            if (seconds < left) {
                in += seconds / inSeconds;
                return;
            }
            seconds -= left;
            in = 1;
            phase = Phase.PLAY;
            time = 0;
        }
        if (phase == Phase.PLAY) {
            float step = TICK * Math.abs(speed);
            if (loop == Loop.LOOP) {
                if (length <= 0) return; // one pose, for good
                time += seconds * speed * (pauses ? length / (length + step) : 1);
                time -= (float) Math.floor(time / length) * length;
                return;
            }
            float left = speed > 0 ? (length - time) / speed : speed < 0 ? time / -speed : Float.MAX_VALUE;
            if (seconds < left || loop == Loop.HOLD) {
                time = Math.clamp(time + seconds * speed, 0, length);
                return;
            }
            seconds -= left;
            time = speed > 0 ? length : 0;
            phase = Phase.OUT;
        }
        if (phase == Phase.OUT) {
            if (outSeconds > 0) out += seconds / outSeconds;
            if (outSeconds <= 0 || out >= 1) {
                out = 1;
                phase = Phase.GONE;
            }
        }
    }

    /** How much it counts. */
    public float weight() {
        return switch (phase) {
            case IN -> in;
            case PLAY -> 1;
            case OUT -> 1 - out;
            case GONE -> 0;
        };
    }

    /** Where in the animation it is; while fading in, at its start. */
    public float at() {
        return phase == Phase.IN ? 0 : time;
    }
}
