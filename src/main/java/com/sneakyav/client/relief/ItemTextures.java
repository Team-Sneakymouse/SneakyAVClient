package com.sneakyav.client.relief;

import com.mojang.blaze3d.platform.NativeImage;
import com.sneakyav.client.relief.mixin.SpriteContentsAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.Stitcher;
import net.minecraft.client.renderer.texture.StitcherException;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.IntBuffer;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Settings: "Item textures". Minecraft puts all item textures on one sheet on the graphics card, whose sizes are powers of
 * two, and keeps the frames of moving ones beside it. For players short of graphics memory textures are halved until the
 * sheet is as small as they chose: those first that suffer least, so small lettering stays readable as long as it can, and
 * none twice. A pack whose sheet is that small already is left alone. The textures of ModelEngine's models, which are on the
 * blocks' sheet, are halved only with the smallest size, because many of their faces show just a pixel or two and come out in a
 * wrong color. No other blocks' textures are.
 */
public final class ItemTextures {

    public enum Size {
        /** As the packs have them. */
        FULL(Long.MAX_VALUE, -1, -1),
        /** 512 MB: half of the largest sheet most graphics cards take. */
        SMALLER(1L << 27, 16, -1),
        /** 256 MB. */
        SMALLEST(1L << 26, 36, MODELS_DAMAGE);

        private final long sheet;
        /** Where only seen textures are on the sheet, those with no more damage are halved: about as many as it would take otherwise. */
        private final int damage, modelDamage;

        Size(long sheet, int damage, int modelDamage) {
            this.sheet = sheet;
            this.damage = damage;
            this.modelDamage = modelDamage;
        }

        public Size next() {
            return values()[(ordinal() + 1) % values().length];
        }

        /** In the settings file. */
        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }

        public String label() {
            return name().charAt(0) + id().substring(1);
        }

        public static Size of(String id) {
            for (Size size : values()) if (size.id().equals(id.trim())) return size;
            return FULL;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");
    /** Smaller ones stay: they are many and take little of the sheet, and have no detail to spare. */
    private static final int SMALL = 32 * 32;

    /** ModelEngine's textures. */
    private static final String MODELS = "modelengine";
    /** Half of what LoM's models need. The next smaller one has no room for them even when all are halved. */
    private static final long MODELS_SHEET = 1L << 25;
    /** Models with a more damaged texture keep it: on a sheet of color swatches every pixel is the color of a whole part. */
    private static final int MODELS_DAMAGE = 47;
    /** Blocks far away need the smaller copies of their textures, and one texture of an awkward size takes them from all. */
    private static final int MIP_LEVELS = 3;

    /** What the player wants, from the next loading on. */
    public static volatile Size size = Size.FULL;
    /** What the packs were last loaded with. */
    private static volatile Size loaded = Size.FULL;

    private ItemTextures() {
    }

    /** Loads the packs again if the choice isn't in effect yet. Client thread. */
    public static void apply() {
        if (size != loaded) Minecraft.getInstance().delayTextureReload();
    }

    /** The items' sheet is about to be made of {@code sprites}. */
    public static void loading(List<SpriteContents> sprites, int largest, int mipLevel) {
        Size size = loaded = ItemTextures.size;
        if (size != Size.FULL && Places.NOW.places == null) shrink("Item", sprites, sprite -> true, 64, size.sheet, largest, mipLevel);
    }

    /** The blocks' sheet, with the models, is about to be made of {@code sprites}. */
    public static void loadingBlocks(List<SpriteContents> sprites, int largest, int mipLevel) {
        Size size = loaded = ItemTextures.size;
        if (size != Size.SMALLEST) return;
        int even = 1 << mipLevel;
        for (SpriteContents sprite : sprites) even = Math.min(even, Halves.even(sprite.width(), sprite.height()));
        int keep = Math.min(even, 1 << MIP_LEVELS);
        shrink("Model", sprites, sprite -> model(sprite) && Halves.even(sprite.width(), sprite.height()) >= 2 * keep, MODELS_DAMAGE, MODELS_SHEET, largest, mipLevel);
    }

    /** Whether it is one of ModelEngine's, which nothing but its models uses. */
    public static boolean model(SpriteContents sprite) {
        return model(sprite.name());
    }

    public static boolean model(Identifier sprite) {
        return sprite.getNamespace().equals(MODELS);
    }

    /** Halves those of {@code sprites} that {@code may} be, up to {@code worst} damage, until they fit on {@code sheet} pixels. */
    private static void shrink(String what, List<SpriteContents> sprites, Predicate<SpriteContents> may, int worst, long sheet, int largest, int mipLevel) {
        if (fits(sprites, Set.of(), sheet, largest, mipLevel)) return;
        // a mod may give several textures one picture: closing it for one would take it from the others
        Map<NativeImage, Integer> uses = new IdentityHashMap<>();
        for (SpriteContents sprite : sprites) uses.merge(image(sprite), 1, Integer::sum);
        List<SpriteContents> candidates = sprites.parallelStream().filter(sprite -> may.test(sprite) && candidate(sprite) && uses.get(image(sprite)) == 1)
                .map(sprite -> new Candidate(sprite, damage(sprite), pixels(sprite)))
                .filter(candidate -> candidate.damage <= worst)
                .sorted(Comparator.comparingInt(Candidate::damage).thenComparing(Comparator.comparingLong(Candidate::pixels).reversed())
                        .thenComparing(candidate -> candidate.sprite.name()))
                .map(Candidate::sprite).toList();
        int count = Halves.count(candidates, ItemTextures::area, sprites.stream().mapToLong(ItemTextures::area).sum(), sheet,
                halved -> fits(sprites, new HashSet<>(candidates.subList(0, halved)), sheet, largest, mipLevel));
        candidates.subList(0, count).parallelStream().forEach(ItemTextures::halve);
        LOG.info("{} textures: halved {} of {}", what, count, sprites.size());
    }

    private record Candidate(SpriteContents sprite, int damage, long pixels) {
    }

    private static int damage(SpriteContents sprite) {
        NativeImage image = image(sprite);
        return Halves.damage(buffer(image), image.getWidth(), image.getHeight());
    }

    private static IntBuffer buffer(NativeImage image) {
        return MemoryUtil.memIntBuffer(image.getPointer(), image.getWidth() * image.getHeight());
    }

    private static boolean candidate(SpriteContents sprite) {
        return area(sprite) > SMALL && sprite.width() % 2 == 0 && sprite.height() % 2 == 0
                && image(sprite).format() == NativeImage.Format.RGBA;
    }

    public static NativeImage image(SpriteContents sprite) {
        return ((SpriteContentsAccessor) sprite).sneakyavclient$image();
    }

    private static long area(SpriteContents sprite) {
        return (long) sprite.width() * sprite.height();
    }

    /** With all frames. */
    private static long pixels(SpriteContents sprite) {
        NativeImage image = image(sprite);
        return (long) image.getWidth() * image.getHeight();
    }

    /** Puts the sheet together as Minecraft will, to see how large it gets. */
    private static boolean fits(List<SpriteContents> sprites, Set<SpriteContents> halved, long sheet, int largest, int mipLevel) {
        Options options = Minecraft.getInstance().options;
        int anisotropy = options.textureFiltering().get() == TextureFilteringMethod.ANISOTROPIC ? options.maxAnisotropyBit().get() : 0;
        List<Entry> entries = sprites.stream().map(sprite -> {
            int by = halved.contains(sprite) ? 2 : 1;
            return new Entry(sprite.name(), sprite.width() / by, sprite.height() / by);
        }).toList();
        int even = 1 << mipLevel;
        for (Entry entry : entries) even = Math.min(even, Halves.even(entry.width, entry.height));
        Stitcher<Entry> stitcher = new Stitcher<>(largest, largest, Integer.numberOfTrailingZeros(even), anisotropy);
        entries.forEach(stitcher::registerSprite);
        try {
            stitcher.stitch();
        } catch (StitcherException e) {
            return false;
        }
        return (long) stitcher.getWidth() * stitcher.getHeight() <= sheet;
    }

    private record Entry(Identifier name, int width, int height) implements Stitcher.Entry {
    }

    /** For the sheet that has only what is seen: halves {@code sprite} now if the player's choice says so. Any thread. */
    public static void shrink(SpriteContents sprite) {
        Size size = loaded;
        if (size == Size.FULL || !candidate(sprite)) return;
        if (damage(sprite) <= (model(sprite) ? size.modelDamage : size.damage)) halve(sprite);
    }

    private static void halve(SpriteContents sprite) {
        SpriteContentsAccessor contents = (SpriteContentsAccessor) sprite;
        NativeImage full = contents.sneakyavclient$image(), half = half(full);
        SpriteImages.Origin origin = ((SpriteImages.Releasable) (Object) full).sneakyavclient$origin();
        if (origin != null) {
            ((SpriteImages.Releasable) (Object) half).sneakyavclient$origin(() -> {
                try (NativeImage again = origin.read()) {
                    return half(again);
                }
            });
        }
        contents.sneakyavclient$image(half);
        contents.sneakyavclient$mipLevels(new NativeImage[]{half});
        contents.sneakyavclient$width(sprite.width() / 2);
        contents.sneakyavclient$height(sprite.height() / 2);
        full.close();
    }

    private static NativeImage half(NativeImage full) {
        int width = full.getWidth(), height = full.getHeight();
        if (width % 2 != 0 || height % 2 != 0) throw new IllegalStateException("No longer an even size: " + width + "x" + height);
        NativeImage half = new NativeImage(full.format(), width / 2, height / 2, false);
        Halves.halve(buffer(full), width, height, buffer(half));
        return half;
    }
}
