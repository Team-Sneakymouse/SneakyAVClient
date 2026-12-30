package com.sneakyav.client.relief.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.MipmapStrategy;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SpriteContents.class)
public interface SpriteContentsAccessor {

    @Accessor("originalImage")
    NativeImage sneakyavclient$image();

    @Mutable
    @Accessor("originalImage")
    void sneakyavclient$image(NativeImage image);

    @Accessor("byMipLevel")
    NativeImage[] sneakyavclient$mipLevels();

    @Accessor("mipmapStrategy")
    MipmapStrategy sneakyavclient$mipmapStrategy();

    @Accessor("alphaCutoffBias")
    float sneakyavclient$alphaCutoffBias();

    @Accessor("byMipLevel")
    void sneakyavclient$mipLevels(NativeImage[] images);

    @Mutable
    @Accessor("width")
    void sneakyavclient$width(int width);

    @Mutable
    @Accessor("height")
    void sneakyavclient$height(int height);
}
