package com.sneakyav.client.relief.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import com.sneakyav.client.relief.FontSheets;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(NativeImage.class)
abstract class NativeImageMixin implements FontSheets.Packed {

    @Unique
    private FontSheets.Png sneakyavclient$png;

    @Override
    public FontSheets.Png sneakyavclient$png() {
        return sneakyavclient$png;
    }

    @Override
    public void sneakyavclient$png(FontSheets.Png png) {
        sneakyavclient$png = png;
    }
}
