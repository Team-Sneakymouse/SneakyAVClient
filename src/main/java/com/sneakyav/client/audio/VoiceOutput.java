package com.sneakyav.client.audio;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What this mod plays songs on: our own voice chat on a server that has it, else Simple Voice Chat, set by
 * voice.SvcPlugin only when that is installed (so this package never loads its classes itself). Null means neither:
 * playback and karaoke are disabled.
 */
public interface VoiceOutput {

    /**
     * The client-local, unpositioned channel of playback slot {@code slot} (one per playing thread), which takes
     * 960-sample 48 kHz mono frames. Always the same channel id for a slot ({@link #slotId}): voice chat keeps a thread,
     * a speaker and a decoder per channel id for a while after it was last used, so plays reuse a few, never one each.
     */
    Consumer<short[]> channel(int slot);

    /**
     * Null if what it plays is heard; otherwise why not: voice chat turned off (or not set up yet), or not connected,
     * when it takes the frames and drops them.
     */
    default String notReady() {
        return null;
    }

    /**
     * How loud the player hears what's on {@code slider} over voice chat: their volume for it times their overall one,
     * 0 while voice chat is off or not connected. Any thread.
     */
    default float volume(String slider) {
        return 0f;
    }

    /** The sound device voice chat plays on, empty for the system's default; null if it doesn't say. */
    default String device() {
        return null;
    }

    /** The player's choice of how voice chat turns places into sound. */
    default AudioType audioType() {
        return AudioType.NORMAL;
    }

    /** How much later voice chat is heard than with its default buffer: the player can change that, and their audio type does. */
    default long laterThanUsualNanos() {
        return 0L;
    }

    /** The fixed channel id of playback slot {@code slot}. */
    static UUID slotId(int slot) {
        return UUID.nameUUIDFromBytes(("sneakyavclient:playback-slot:" + slot).getBytes(StandardCharsets.UTF_8));
    }

    static VoiceOutput get() {
        VoiceOutput own = Holder.own.get();
        return own != null ? own : Holder.output;
    }

    /** Our own voice chat's, which gives null while it isn't connected. */
    static void own(Supplier<VoiceOutput> own) {
        Holder.own = own;
    }

    static void set(VoiceOutput output) {
        Holder.output = output;
    }

    final class Holder {
        private static volatile VoiceOutput output;
        private static volatile Supplier<VoiceOutput> own = () -> null;

        private Holder() {
        }
    }
}
