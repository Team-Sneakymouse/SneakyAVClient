package com.sneakyav.client.video.gpu;

import net.minecraft.resources.Identifier;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Map id -> the video tile texture that replaces it. Read by MapRendererMixin on the render thread. A map id belongs to
 * one screen at a time (VideoModule refuses a SCREEN whose maps another screen uses), and a screen only removes its own
 * binding, so one screen can never take another's map away.
 */
public final class MapBindings {
    private static final Map<Integer, Identifier> BOUND = new ConcurrentHashMap<>();

    private MapBindings() { }

    public static void bind(int mapId, Identifier texture) {
        BOUND.put(mapId, texture);
    }

    /** Removes the binding only if it is still {@code texture} (the caller's). */
    public static void unbind(int mapId, Identifier texture) {
        BOUND.remove(mapId, texture);
    }

    public static Identifier get(int mapId) {
        return BOUND.isEmpty() ? null : BOUND.get(mapId);
    }
}
