package com.sneakysoundclient;

import java.util.function.Consumer;

/**
 * Bridge to Simple Voice Chat, set by voice.SvcPlugin only when SVC is installed (so this package never loads SVC
 * classes itself). Null means no SVC: playback and karaoke are disabled.
 */
public interface VoiceOutput {

    /** Opens a client-local, unpositioned channel that takes 960-sample 48 kHz mono frames. */
    Consumer<short[]> openChannel();

    /** Whether the player has voice chat turned off (or hasn't set it up yet): nothing it plays is heard. */
    default boolean disabled() {
        return false;
    }

    static VoiceOutput get() {
        return Holder.output;
    }

    static void set(VoiceOutput output) {
        Holder.output = output;
    }

    final class Holder {
        private static volatile VoiceOutput output;

        private Holder() {
        }
    }
}
