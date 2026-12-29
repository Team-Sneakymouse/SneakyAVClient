package com.sneakyav.client.relief.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SpriteContents.class)
interface SpriteContentsAccessor {

    @Accessor("originalImage")
    NativeImage sneakyavclient$image();
}
