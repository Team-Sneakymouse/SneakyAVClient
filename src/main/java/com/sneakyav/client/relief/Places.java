package com.sneakyav.client.relief;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;

/** Says where on its sheet a texture is, if that can change after the models were made. */
public interface Places {
    /** Null if textures stay where Minecraft put them. */
    Holder NOW = new Holder();

    final class Holder {
        public volatile Places places;
    }

    /** Changes when textures have moved. */
    int generation();

    /** Whether textures on the sheet {@code sprite} is on can move. */
    boolean moves(TextureAtlasSprite sprite);

    /** Points each of {@code quads} at where its texture is; false if one is still on its way, so that this has to be done again. */
    boolean place(BakedQuad[] quads);
}
