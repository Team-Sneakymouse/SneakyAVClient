package com.sneakyav.client.relief.sheet.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Transparency;
import com.sneakyav.client.relief.sheet.AlphaBits;
import com.sneakyav.client.relief.sheet.PlannedSprites;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SpriteContents.class)
abstract class SheetContentsMixin implements PlannedSprites.Bits {

    @Unique
    private volatile AlphaBits sneakyavclient$bits;

    @Override
    public void sneakyavclient$bits(AlphaBits bits) {
        sneakyavclient$bits = bits;
    }

    @Override
    public AlphaBits sneakyavclient$bits() {
        return sneakyavclient$bits;
    }

    @WrapOperation(method = "isTransparent", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;getPixel(II)I"))
    private int sneakyavclient$pixel(NativeImage image, int x, int y, Operation<Integer> pixel) {
        AlphaBits bits = sneakyavclient$bits;
        return bits == null ? pixel.call(image, x, y) : bits.clear(x, y) ? 0 : -1;
    }

    @WrapOperation(method = "computeTransparency", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;computeTransparency(IIII)Lcom/mojang/blaze3d/platform/Transparency;"))
    private Transparency sneakyavclient$transparency(NativeImage image, int x0, int y0, int x1, int y1, Operation<Transparency> transparency) {
        AlphaBits bits = sneakyavclient$bits;
        return bits == null ? transparency.call(image, x0, y0, x1, y1) : bits.transparency(x0, y0, x1, y1);
    }

    /** The items' sheet has no smaller copies, and what this does to clear pixels nobody sees. It would read every picture again. */
    @Inject(method = "increaseMipLevel", at = @At("HEAD"), cancellable = true)
    private void sneakyavclient$noMips(int mipLevel, CallbackInfo ci) {
        if (sneakyavclient$bits != null) ci.cancel();
    }
}
