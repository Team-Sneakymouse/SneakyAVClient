package com.sneakyav.client.audio.voice;

import com.sneakyav.client.audio.MixerModel;
import com.sneakyav.client.voice.VoiceClient;

import java.util.List;

/**
 * The server's sounds and their volumes, for the audio menu's Server sounds tab: of our own voice chat on a server that has
 * it, else of Simple Voice Chat. As with {@link VoiceChat}, nothing here throws. Client thread only.
 */
public interface SoundVolumes {
    boolean soundsSupported();

    /** The categories server plugins registered, by name; "Everything else" first where there is such a volume. */
    List<MixerModel.Sound> sounds();

    /** The ids of the categories server plugins registered. */
    List<String> categories();

    double categoryVolume(String category);

    /** Takes effect at once; {@link #saveCategories} keeps it. */
    void categoryVolume(String category, double volume);

    void saveCategories();

    /** Whether {@link #categoryLevel} works. */
    boolean categoryLevels();

    /** As {@link PlayerVolumes#playerLevel}, for a category a server plugin registered. */
    double categoryLevel(String category);

    /** A volume over all of them. */
    double overallVolume();

    /** Of the voice chat in use, or null while there is none. */
    static SoundVolumes current() {
        return VoiceClient.get().connected() ? VoiceClient.get().sounds() : VoiceChat.get();
    }
}
