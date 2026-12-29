package com.sneakyav.client.relief;

import net.minecraft.client.Minecraft;
import org.lwjgl.system.jemalloc.JEmalloc;

/**
 * Gives the computer back what loading the packs has freed. The library Minecraft keeps images with holds on to freed
 * memory for the thread that used it, and the threads that load packs have nothing more to do afterwards.
 */
public final class FreedMemory {
    /** All arenas together: MALLCTL_ARENAS_ALL. */
    private static final String PURGE = "arena.4096.purge";
    private static volatile boolean wanted;

    private FreedMemory() {
    }

    /** Images were freed by the loading that is going on. */
    public static void loading() {
        wanted = true;
    }

    /** Every tick: once the loading screen is gone. */
    public static void tick(Minecraft client) {
        if (!wanted || client.gui.overlay() != null) return;
        wanted = false;
        Thread.ofPlatform().daemon().name("SneakyAV freed memory").start(() -> {
            try {
                JEmalloc.je_mallctl(PURGE, null, null, null);
            } catch (Throwable none) { // another library is set, and does as it does
            }
        });
    }
}
