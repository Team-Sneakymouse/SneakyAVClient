package com.sneakyav.client.video.gpu;

import net.minecraft.resources.Identifier;

import java.util.ArrayDeque;

/**
 * Texture ids for video targets, from a fixed pool and reused. Minecraft keeps what it builds per texture id for good
 * ({@code RenderTypes.text} memoizes a render type per id, the map renderer likewise), so ids made per screen would
 * grow without bound as screens come and go. An id goes back only once its texture is released. Render thread only.
 */
public final class TextureIds {
    private TextureIds() { }

    /** Ids at most: as many targets as the default GPU object limit allows (two objects each). */
    public static final int POOL = 2048;

    private static final ArrayDeque<Identifier> free = new ArrayDeque<>();
    private static int made;

    /** Whether {@code n} ids can be taken now. */
    public static boolean available(int n) {
        return free.size() + (POOL - made) >= n;
    }

    public static Identifier take() {
        Identifier id = free.poll();
        if (id != null) return id;
        if (made >= POOL) throw new IllegalStateException("all " + POOL + " video texture ids are in use");
        return Identifier.fromNamespaceAndPath("sneakyav", "video/t" + made++);
    }

    /** Back to the pool; only after the texture under it was released. */
    public static void give(Identifier id) {
        free.push(id);
    }
}
