package com.sneakyav.client.relief.mixin;

import net.minecraft.client.gui.font.GlyphStitcher;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(GlyphStitcher.class)
interface GlyphStitcherAccessor {

    @Accessor("textureManager")
    TextureManager sneakyavclient$textures();

    @Accessor("texturePrefix")
    Identifier sneakyavclient$font();
}
