package com.sneakyav.client.relief;

import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import com.mojang.blaze3d.platform.NativeImage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;

/**
 * Font images only while they are needed. Minecraft keeps the image of every bitmap font in memory, decoded and once per
 * font that names it, and a second copy on the graphics card from the first letter drawn off it. Here the first is let go
 * as soon as the letters are measured, with the PNG kept instead (once, however many fonts use it), and is decoded again
 * when a letter is drawn that isn't in the font texture yet. Of the second only those used last stay.
 */
public final class FontSheets {
    /** Off with -Dsneakyav.fonts=vanilla, to compare. */
    public static final boolean ON = !"vanilla".equals(System.getProperty("sneakyav.fonts"));
    /** What the copies on the graphics card may take together. The one in use stays even when it is larger. */
    static final long MOST_BYTES = 32 << 20;

    private static final Interner<Png> PNGS = Interners.newWeakInterner();
    /** Render thread. */
    private static final Recent<GpuCopy> COPIES = new Recent<>(MOST_BYTES, GpuCopy::sneakyavclient$free);

    /** A file's bytes; equal files are one. */
    public static final class Png {
        private final byte[] bytes;
        private final int hash;

        private Png(byte[] bytes) {
            this.bytes = bytes;
            hash = Arrays.hashCode(bytes);
        }

        public static Png of(byte[] bytes) {
            return PNGS.intern(new Png(bytes));
        }

        public NativeImage decode() {
            try {
                return NativeImage.read(new ByteArrayInputStream(bytes));
            } catch (IOException e) { // it was decoded before
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof Png png && hash == png.hash && Arrays.equals(bytes, png.bytes);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /** A {@link NativeImage} that may have been let go, and what it is decoded from then. */
    public interface Packed {
        Png sneakyavclient$png();

        void sneakyavclient$png(Png png);
    }

    /** A font's image, for its copy on the graphics card. */
    public interface GpuCopy {
        /** Frees the copy; the next letter makes a new one. */
        void sneakyavclient$free();
    }

    private FontSheets() {
    }

    /** {@code image} decoded again if it was let go, for the caller to close; null if it's still there. */
    public static NativeImage unpack(NativeImage image) {
        Png png = image.isClosed() ? ((Packed) (Object) image).sneakyavclient$png() : null;
        return png == null ? null : png.decode();
    }

    /** {@code sheet} was drawn from: what was used longest ago goes, if they are too much together. */
    public static void used(GpuCopy sheet, long bytes) {
        COPIES.used(sheet, bytes);
    }

    /** The copy of {@code sheet} is gone. */
    public static void gone(GpuCopy sheet) {
        COPIES.forget(sheet);
    }
}
