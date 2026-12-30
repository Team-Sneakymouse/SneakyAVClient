package com.sneakyav.client.video.gpu;

import com.sneakyav.protocol.VideoMessage;

/**
 * A feed's picture on a map screen whose picture covers only part of its maps ({@link VideoMessage.Screen#pictureWidth}), such as a
 * TV's: fitted into that part in its own shape, with black bars, and the rest of the maps see-through as it is without the mod. No
 * Minecraft classes, so it is unit tested.
 */
public final class MapPicture {
    /** Pixels along a map. */
    private static final int MAP = 128;
    /** The most a map's texture has along a side, however small a part of it the picture is on. */
    static final int MAX_TILE = 1024;

    /**
     * What a map shows: the part of the picture under all of it, in shares of the picture (may reach past 0..1: black there), and which
     * part of the map, in shares of the map, belongs to the picture's place (the rest is see-through).
     */
    public record Part(float u, float v, float w, float h, float left, float top, float right, float bottom) {
        /** A target that only shows picture. */
        static Part inside(float u, float v, float w, float h) {
            return new Part(u, v, w, h, -1, -1, 2, 2);
        }
    }

    /** Pixels along a side of each map's texture. */
    public final int tile;
    private final VideoMessage.Screen screen;
    private final double x, y, w, h;

    /** For a feed whose largest picture is {@code width} x {@code height}. */
    public MapPicture(VideoMessage.Screen screen, int width, int height) {
        this.screen = screen;
        double scale = Math.min((double) screen.pictureWidth() / width, (double) screen.pictureHeight() / height);
        w = width * scale;
        h = height * scale;
        x = screen.pictureX() + (screen.pictureWidth() - w) / 2;
        y = screen.pictureY() + (screen.pictureHeight() - h) / 2;
        tile = (int) Math.clamp(Math.round(MAP / scale), 16, MAX_TILE);
    }

    public static boolean partial(VideoMessage.Screen s) {
        return s.kind() == VideoMessage.KIND_MAPS && s.pictureWidth() > 0;
    }

    public Part part(int col, int row) {
        double left = col * MAP, top = row * MAP;
        return new Part((float) ((left - x) / w), (float) ((top - y) / h), (float) (MAP / w), (float) (MAP / h),
                (float) (screen.pictureX() - left) / MAP, (float) (screen.pictureY() - top) / MAP,
                (float) (screen.pictureX() + screen.pictureWidth() - left) / MAP,
                (float) (screen.pictureY() + screen.pictureHeight() - top) / MAP);
    }
}
