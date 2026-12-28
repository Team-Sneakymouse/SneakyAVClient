package com.sneakyav.client.audio.voice;

import com.sneakyav.client.audio.MixerModel;

import java.util.List;

/**
 * Everything the audio menu needs from Simple Voice Chat, so the menu itself knows nothing of it. Set only when voice
 * chat is installed. Nothing here throws: what this version of voice chat doesn't have or can't do says so, and stays
 * off. Client thread only.
 */
public interface VoiceChat extends PlayerVolumes {

    /** Voice chat's screens. */
    enum Page { SPEAKER, MICROPHONE, SETTINGS, MENU, VOLUMES }

    /** False only while its first-time setup is known to be unfinished: then its key is left to it. */
    boolean setupFinished();

    /** The chosen device's name, empty for the system's default; null if it doesn't say. */
    String speaker();

    String microphone();

    boolean canOpen(Page page);

    /** The screen, going back to {@code parent} where it can, or null if it can't be made. */
    Object screen(Page page, Object parent);

    boolean isOwnScreen(Object screen);

    /** Whether the microphone is muted; null if this version can't say or change it. */
    Boolean muted();

    void muted(boolean muted);

    /** Whether voice chat is turned off (all sound); null if this version can't say or change it. */
    Boolean disabled();

    /** Whether it can be turned back on now. */
    boolean canEnable();

    void disabled(boolean disabled);

    /** Whether voice chat's icons (on the screen and over players) are hidden; null if this version can't say or change it. */
    Boolean iconsHidden();

    /** Takes effect at once and is saved, as with voice chat's own button and key. */
    void iconsHidden(boolean hidden);

    boolean soundsSupported();

    /** "Everything else" first, then the categories server plugins registered, by name. */
    List<MixerModel.Sound> sounds();

    /** The ids of the categories server plugins registered. */
    List<String> categories();

    double categoryVolume(String category);

    /** Takes effect at once; {@link #saveCategories} writes it to voice chat's own config file. */
    void categoryVolume(String category, double volume);

    void saveCategories();

    /** Whether {@link #categoryLevel} works. */
    boolean categoryLevels();

    /** As {@link #playerLevel}, for a category a server plugin registered. */
    double categoryLevel(String category);

    static VoiceChat get() {
        return Holder.voice;
    }

    static void set(VoiceChat voice) {
        Holder.voice = voice;
    }

    final class Holder {
        private static VoiceChat voice;

        private Holder() {
        }
    }
}
