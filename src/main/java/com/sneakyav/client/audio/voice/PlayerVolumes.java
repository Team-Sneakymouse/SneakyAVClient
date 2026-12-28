package com.sneakyav.client.audio.voice;

import com.sneakyav.client.voice.VoiceClient;

import java.util.List;
import java.util.UUID;

/**
 * The players of whichever voice chat is in use, for the audio menu's Players tab: ours on a server that has it, else
 * Simple Voice Chat. As with {@link VoiceChat}, nothing here throws. Client thread only.
 */
public interface PlayerVolumes {

    /** An account on the server that voice chat knows of; {@code group} is its voice chat group, or null. */
    record Account(UUID id, String name, UUID group) {
    }

    boolean playersSupported();

    /** Everyone else on the server. */
    List<Account> players();

    double playerVolume(UUID player);

    /** Takes effect at once; {@link #savePlayers} keeps it. */
    void playerVolume(UUID player, String name, double volume);

    void savePlayers();

    /** The server's voice chat distance in blocks, or 0 while that isn't known. */
    double range();

    /** Your own voice chat group, or null. */
    UUID ownGroup();

    boolean talking(UUID player);

    /**
     * The peak level of what was last played for this player, in dB below full scale before any volume; -127 when
     * nothing came just now or this version can't say.
     */
    double playerLevel(UUID player);

    /**
     * How much of {@code player}'s voice reaches you, 0 to 1, if this voice chat knows how it was said (shouted, or on the
     * phone); else {@code byDistance}, worked out from how far they are.
     */
    default double nearness(UUID player, double byDistance) {
        return byDistance;
    }

    /** Whether {@link #playerLevel} works. */
    boolean playerLevels();

    /** Voice chat's own overall volume, over all the others. */
    double overallVolume();

    /** Of the voice chat in use, or null while there is none. */
    static PlayerVolumes current() {
        return VoiceClient.get().connected() ? VoiceClient.get().players() : VoiceChat.get();
    }
}
