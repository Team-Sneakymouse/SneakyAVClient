package com.sneakyav.client.relief;

import net.minecraft.client.Minecraft;
import org.lwjgl.system.jemalloc.JEmalloc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Gives the computer back what loading the packs has freed. The library Minecraft keeps images with holds on to freed
 * memory for the thread that used it, and the threads that load packs have nothing more to do afterwards.
 */
public final class FreedMemory {
    /** All arenas together: MALLCTL_ARENAS_ALL. */
    private static final String PURGE = "arena.4096.purge";
    /** Ticks after the loading screen: other mods may still be reading the pictures in the background. */
    private static final int WAIT = 100;
    private static final List<Runnable> ALWAYS = new CopyOnWriteArrayList<>();

    /** Render thread. */
    private static final Map<Object, Runnable> RELEASE = new LinkedHashMap<>();
    private static int waited;

    private FreedMemory() {
    }

    /** Packs are being loaded; {@code then} frees what of {@code what} is not needed once all mods are done with it. */
    public static void loaded(Object what, Runnable then) {
        RELEASE.put(what, then);
        waited = 0;
    }

    /** {@code clear} runs after every loading. Any thread. */
    static void always(Runnable clear) {
        ALWAYS.add(clear);
    }

    /** Every tick. */
    public static void tick(Minecraft client) {
        if (RELEASE.isEmpty() || client.gui.overlay() != null || ++waited < WAIT) return;
        RELEASE.values().forEach(Runnable::run);
        RELEASE.clear();
        ALWAYS.forEach(Runnable::run);
        Thread.ofPlatform().daemon().name("SneakyAV freed memory").start(() -> {
            try {
                JEmalloc.je_mallctl(PURGE, null, null, null);
            } catch (Throwable none) { // another library is set, and does as it does
            }
        });
    }
}
