package com.sneakyav.client.relief.mixin;

import com.sneakyav.client.relief.ItemTextures;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.concurrent.Executor;

@Mixin(SpriteLoader.class)
abstract class SpriteLoaderMixin {

    @Shadow
    @Final
    private Identifier location;
    @Shadow
    @Final
    private int maxSupportedTextureSize;

    @Inject(method = "stitch", at = @At("HEAD"))
    private void sneakyavclient$stitch(List<SpriteContents> sprites, int mipLevel, Executor executor, CallbackInfoReturnable<?> cir) {
        if (location.equals(TextureAtlas.LOCATION_ITEMS)) ItemTextures.loading(sprites, maxSupportedTextureSize, mipLevel);
        if (location.equals(TextureAtlas.LOCATION_BLOCKS)) ItemTextures.loadingBlocks(sprites, maxSupportedTextureSize, mipLevel);
    }
}
