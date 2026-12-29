package com.sneakyav.client.relief.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.platform.NativeImage;
import com.sneakyav.client.relief.SpriteImages;
import net.minecraft.client.renderer.texture.atlas.SpriteResourceLoader;
import net.minecraft.server.packs.resources.Resource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.io.InputStream;

@Mixin(SpriteResourceLoader.class)
interface SpriteResourceLoaderMixin {

    @WrapOperation(method = "lambda$create$0", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;read(Ljava/io/InputStream;)Lcom/mojang/blaze3d/platform/NativeImage;"))
    private static NativeImage sneakyavclient$read(InputStream in, Operation<NativeImage> read, @Local(argsOnly = true) Resource resource) {
        NativeImage image = read.call(in);
        if (SpriteImages.ON) ((SpriteImages.Releasable) (Object) image).sneakyavclient$origin(() -> {
            try (InputStream again = resource.open()) {
                return NativeImage.read(again);
            }
        });
        return image;
    }
}
