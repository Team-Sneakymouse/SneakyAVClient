package com.sneakyav.client.relief;

import com.mojang.blaze3d.platform.NativeImage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

/**
 * Item pictures only until they are on the graphics card. Minecraft keeps the decoded image of every sprite for as long
 * as the packs are loaded, though it reads them only while it makes the models, before. Here they are let go then. An
 * image that is read later all the same, by another mod for example, is decoded from its pack again and stays.
 */
public final class SpriteImages {
    /** Off with -Dsneakyav.sprites=vanilla, to compare. */
    public static final boolean ON = !"vanilla".equals(System.getProperty("sneakyav.sprites"));
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");

    @FunctionalInterface
    public interface Origin {
        NativeImage read() throws IOException;
    }

    /** A {@link NativeImage} that can be read again. */
    public interface Releasable {
        void sneakyavclient$origin(Origin origin);

        /** Null if it can't be. */
        Origin sneakyavclient$origin();

        /** Frees the pixels until somebody asks for them, if they can be read again. */
        void sneakyavclient$release();
    }

    private SpriteImages() {
    }

    /** What {@code origin} holds, for an image of this size; a clear one if it can't be read or has changed. */
    public static NativeImage read(Origin origin, NativeImage.Format format, int width, int height) {
        try {
            NativeImage image = origin.read();
            if (image.format() == format && image.getWidth() == width && image.getHeight() == height) return image;
            image.close();
            LOG.warn("An item picture is another one than before");
        } catch (IOException | RuntimeException e) {
            LOG.warn("Couldn't read an item picture again", e);
        }
        return new NativeImage(format, width, height, true);
    }
}
