package com.sneakysoundclient;

import java.util.function.Consumer;

/**
 * Bridge to Simple Voice Chat, set by voice.SvcPlugin only when SVC is installed (so this package never loads SVC
 * classes itself). Null means no SVC: playback and karaoke are disabled.
 */
public interface VoiceOutput {

    /** Opens a client-local, unpositioned channel that takes 960-sample 48 kHz mono frames. */
    Consumer<short[]> openChannel();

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
