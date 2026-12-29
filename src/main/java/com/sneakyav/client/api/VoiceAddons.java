package com.sneakyav.client.api;

/** Where a {@link VoiceAddon} is set. */
public final class VoiceAddons {
    private static final VoiceAddon NONE = new VoiceAddon() { };
    private static volatile VoiceAddon now = NONE;

    private VoiceAddons() { }

    /** From here on; there is one at a time. */
    public static void use(VoiceAddon addon) {
        now = addon;
    }

    public static VoiceAddon now() {
        return now;
    }
}
