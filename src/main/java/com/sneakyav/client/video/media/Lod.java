package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;

import java.util.List;

/**
 * Level of detail: the smallest rendition at least as tall as the screen's projected height in pixels, with
 * hysteresis so a player standing at a boundary doesn't switch every segment. Beyond {@code maxBlocks}, or off screen
 * for longer than {@code offscreenPauseMs}: {@code null}, which pauses decoding (the last frame stays up). A screen
 * paused for distance (at {@code maxBlocks} or beyond) plays again only once nearer than {@code maxBlocks - wakeMargin}, so walking along the boundary
 * doesn't pause and resume it (and sleep and wake it, which remakes its textures) over and over.
 */
public final class Lod {
    public double hysteresis = 0.2, maxBlocks = 96, wakeMargin = 8;
    public long offscreenPauseMs = 1000;
    private String current;
    private boolean tooFar;
    private long offscreenSince = -1;

    /** Projected height in pixels of something {@code heightBlocks} tall at {@code distance}, vertical fov in degrees. */
    public static double projectedPx(double heightBlocks, double distance, double fovDeg, int viewportH) {
        double d = Math.max(distance, 0.5);
        return heightBlocks / (2 * d * Math.tan(Math.toRadians(fovDeg) / 2)) * viewportH;
    }

    /** @param renditions sorted by height, smallest first */
    public String choose(List<VideoMessage.Rendition> renditions, double projectedPx, double distance, boolean visible, long nowMs) {
        // pause at maxBlocks or beyond, seen or not; once paused, play again only nearer than maxBlocks - wakeMargin
        if (distance >= maxBlocks || (tooFar && distance >= maxBlocks - wakeMargin)) {
            tooFar = true;
            return current = null;
        }
        tooFar = false;
        if (!visible) {
            if (offscreenSince < 0) offscreenSince = nowMs;
            if (nowMs - offscreenSince > offscreenPauseMs) current = null;
            return current;
        }
        offscreenSince = -1;
        VideoMessage.Rendition pick = renditions.getLast();
        for (VideoMessage.Rendition r : renditions) {
            if (r.height() >= projectedPx) {
                pick = r;
                break;
            }
        }
        if (current != null && !current.equals(pick.name())) {
            for (VideoMessage.Rendition r : renditions) {
                if (!r.name().equals(current)) continue;
                // go down only once the smaller one clearly fits; go up only once the current one is clearly too small
                if (r.height() > pick.height() && projectedPx > pick.height() * (1 - hysteresis)) return current;
                if (r.height() < pick.height() && projectedPx < r.height() * (1 + hysteresis)) return current;
            }
        }
        return current = pick.name();
    }
}
