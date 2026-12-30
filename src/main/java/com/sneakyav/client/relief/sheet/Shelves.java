package com.sneakyav.client.relief.sheet;

import java.util.ArrayList;
import java.util.List;

/** Finds places for rectangles on a sheet, side by side on shelves as high as the first one put there. Knows nothing of Minecraft. */
final class Shelves {
    /** Shelves have heights that are multiples of this, so that nearly equal pictures share them. */
    private static final int STEP = 8;

    private final int width, height;
    private final List<Shelf> shelves = new ArrayList<>();
    private int used;

    private static final class Shelf {
        final int y, height;
        int x;

        Shelf(int y, int height) {
            this.y = y;
            this.height = height;
        }
    }

    record Place(int x, int y) {
    }

    Shelves(int width, int height) {
        this.width = width;
        this.height = height;
    }

    /** Whether there is room for one more. */
    boolean fits(int w, int h) {
        if (w > width) return false;
        if (height - used >= h) return true;
        for (Shelf shelf : shelves) if (shelf.height >= h && width - shelf.x >= w) return true;
        return false;
    }

    /** Null if there is no room. */
    Place put(int w, int h) {
        Shelf best = null;
        for (Shelf shelf : shelves) {
            if (shelf.height >= h && width - shelf.x >= w && (best == null || shelf.height < best.height)) best = shelf;
        }
        int own = Math.min((h + STEP - 1) / STEP * STEP, height - used);
        // a shelf of its own if the best one would waste more than a third
        if (own >= h && w <= width && (best == null || best.height > own + own / 2)) {
            shelves.add(best = new Shelf(used, own));
            used += own;
        }
        if (best == null) return null;
        Place place = new Place(best.x, best.y);
        best.x += w;
        return place;
    }
}
