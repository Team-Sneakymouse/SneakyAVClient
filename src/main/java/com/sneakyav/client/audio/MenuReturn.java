package com.sneakyav.client.audio;

/**
 * Brings our menu back when a voice chat screen it opened closes to the game: most of those screens have no way back of
 * their own in a world. No mixins: the client tick watches what is shown, so voice chat moves between its screens as it
 * likes. No Minecraft classes here, so it can be tested alone. Client thread only.
 */
final class MenuReturn {

    private boolean following;

    /** Our menu opened one of voice chat's screens. */
    void opened() {
        following = true;
    }

    /** The connection ended or a new one began: the screen we opened belonged to the old one. */
    void forget() {
        following = false;
    }

    /**
     * Every tick, with the screen shown now (null in the game): true, once, when our menu should open again. Anything
     * that isn't voice chat's takes over from us, so nothing is brought back after it.
     */
    boolean closed(Object screen, boolean voiceChats) {
        if (!following || voiceChats) return false;
        following = false;
        return screen == null;
    }
}
