package com.sneakyav.client.relief.sheet;

import com.mojang.blaze3d.platform.NativeImage;
import com.sneakyav.client.relief.ItemTextures;
import com.sneakyav.client.relief.SpriteImages;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.atlas.SpriteResourceLoader;

import java.util.Collection;

/** The items' textures while the packs load: each is read, looked at and let go, so that they are never all in memory. */
public final class PlannedSprites {

    /** On {@link SpriteContents}. */
    public interface Bits {
        void sneakyavclient$bits(AlphaBits bits);

        AlphaBits sneakyavclient$bits();
    }

    /** On a list of sprites to load: which sheet it is for. */
    public interface For {
        void sneakyavclient$sheet(net.minecraft.resources.Identifier sheet);
    }

    private PlannedSprites() {
    }

    public static SpriteResourceLoader lettingGo(SpriteResourceLoader loader) {
        return (id, resource) -> {
            SpriteContents contents = loader.loadSprite(id, resource);
            if (contents == null) return null;
            NativeImage picture = ItemTextures.image(contents);
            if (((SpriteImages.Releasable) (Object) picture).sneakyavclient$origin() == null || picture.format() != NativeImage.Format.RGBA) return contents;
            ((Bits) contents).sneakyavclient$bits(AlphaBits.of(picture));
            SpriteImages.release(contents);
            return contents;
        };
    }

    /** All models are made. */
    static void done(Collection<TextureAtlasSprite> sprites) {
        for (TextureAtlasSprite sprite : sprites) ((Bits) sprite.contents()).sneakyavclient$bits(null);
    }
}
