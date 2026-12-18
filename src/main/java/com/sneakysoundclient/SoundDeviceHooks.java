package com.sneakysoundclient;

import org.lwjgl.openal.ALC10;

/**
 * Where the hooks in Minecraft's sound library end up (mixin.SoundLibraryMixin), on whatever thread it opens and closes
 * its device. Nothing thrown gets back to Minecraft. Loaded early, so it names nothing of Minecraft's.
 */
public final class SoundDeviceHooks {

    /** Both hooks are in Minecraft's sound library. Set as that class loads, before it opens a device. */
    public static volatile boolean inPlace;
    private static volatile VoiceEngine engine;
    /** A device was opened and not closed since. */
    private static boolean open;

    private SoundDeviceHooks() {
    }

    /** {@code voiceChat}: whether it's installed. Without it there are no sliders, and nothing to take over from. */
    static synchronized void begin(VoiceEngine voices, boolean voiceChat) {
        if (!voiceChat) {
            voices.unavailable("voice chat isn't installed");
        }
        voices.begin();
        if (voiceChat) engine = voices;
    }

    public static synchronized void opened() {
        try {
            VoiceEngine voices = engine;
            if (voices == null) return;
            if (!inPlace) {
                SneakySoundClient.LOGGER.warn("This version of Minecraft's sound isn't known: voices stay on voice chat");
                voices.unavailable("unknown sound library");
                return;
            }
            long context = ALC10.alcGetCurrentContext();
            long device = context == 0 ? 0 : ALC10.alcGetContextsDevice(context);
            if (device == 0) return;
            open = true;
            voices.deviceOpened(() -> new AlSpeaker(device));
        } catch (Throwable e) {
            SneakySoundClient.LOGGER.warn("Voices can't use Minecraft's sound device: {}", e.toString());
        }
    }

    public static synchronized void closing() {
        try {
            if (!open) return;
            open = false;
            engine.deviceClosing();
        } catch (Throwable e) {
            SneakySoundClient.LOGGER.warn("Voices couldn't let go of the sound device: {}", e.toString());
        }
    }
}
