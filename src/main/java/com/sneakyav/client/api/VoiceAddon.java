package com.sneakyav.client.api;

import java.util.UUID;

/**
 * What another client mod of ours does with the voice chat, such as SneakyShadowDancing's partner key. Set with {@link VoiceAddons#use}.
 * The microphone's methods are called on its thread, for every 20 ms that could be sent; none of them may block. Nothing here
 * gets around the player's own mute or a server's.
 */
public interface VoiceAddon {
    /** Whose voice a frame is. */
    enum Whose { OWN, OTHER, NOBODY }

    /** Whether the player talks now as though push to talk were held, also when they talk by voice. */
    default boolean talks() {
        return false;
    }

    /**
     * A frame is about to be sent. {@link Whose#OTHER} lets {@link #encoded} mark it; {@link Whose#NOBODY} keeps it back, which ends the talk.
     *
     * @param ownKey whether one of voice chat's own keys is held
     * @param tail   how many frames are still sent once nobody holds a key
     */
    default Whose frame(boolean ownKey, int tail) {
        return Whose.OWN;
    }

    /** What to send for the {@link Whose#OTHER} frame that {@link #frame} was asked about; at most one byte longer. */
    default byte[] encoded(byte[] opus) {
        return opus;
    }

    /** The talk ended. */
    default void ended() {
    }

    /** There is nothing to send for this frame: the player doesn't talk. */
    default void silence() {
    }

    /**
     * 20 ms of the player's own voice as it comes out of {@code body}, before any volume; 48 kHz mono, only valid during the call. True =
     * it isn't played, as whoever talks shouldn't hear themselves. The playback thread.
     *
     * @param from where it comes from and how far it carries, or null if from everywhere
     */
    default boolean ownVoice(UUID body, short[] pcm, Place from) {
        return false;
    }

    record Place(double x, double y, double z, float range) { }
}
