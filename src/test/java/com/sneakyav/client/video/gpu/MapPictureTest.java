package com.sneakyav.client.video.gpu;

import com.sneakyav.protocol.VideoMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapPictureTest {
    /** A picture w x h at x, y on 3 x 1 maps. */
    private static VideoMessage.Screen screen(int x, int y, int w, int h) {
        return new VideoMessage.Screen(1, VideoMessage.KIND_MAPS, 0, 0, 0, 1, 0, 0, 0, 1, 0, 3, 1, List.of(1, 2, 3), x, y, w, h);
    }

    /** Where on the picture (0..1) a pixel of the maps falls. */
    private static double u(MapPicture p, double pixel) {
        MapPicture.Part part = p.part((int) (pixel / 128), 0);
        return part.u() + pixel % 128 / 128 * part.w();
    }

    @Test
    void aPictureOfThePlacesShapeFillsIt() {
        MapPicture p = new MapPicture(screen(80, 1, 224, 126), 1280, 720);
        assertEquals(0, u(p, 80), 1e-4);
        assertEquals(1, u(p, 304), 1e-4);
        MapPicture.Part first = p.part(0, 0), middle = p.part(1, 0);
        assertEquals(80 / 128f, first.left(), 1e-6);
        assertTrue(first.right() > 1 && middle.left() < 0, "the maps join without a gap");
        assertEquals(1 / 128f, middle.top(), 1e-6);
        assertEquals(127 / 128f, middle.bottom(), 1e-6);
        assertEquals(Math.round(128 * 1280 / 224.0), p.tile);
    }

    @Test
    void anotherShapeIsFittedInWithBars() {
        MapPicture p = new MapPicture(screen(100, 0, 160, 120), 1280, 720); // 16:9 in 4:3: 160 x 90, 15 above and below
        MapPicture.Part part = p.part(1, 0);
        assertEquals(-15 / 90f, part.v(), 1e-4);
        assertEquals(0, part.top(), 1e-6);
        assertEquals(0, u(p, 100), 1e-4);
    }

    @Test
    void texturesStaySmall() {
        assertEquals(MapPicture.MAX_TILE, new MapPicture(screen(0, 0, 16, 16), 3840, 2160).tile);
    }
}
