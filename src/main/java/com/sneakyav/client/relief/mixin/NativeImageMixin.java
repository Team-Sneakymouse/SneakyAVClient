package com.sneakyav.client.relief.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import com.sneakyav.client.relief.FontSheets;
import com.sneakyav.client.relief.SpriteImages;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NativeImage.class)
abstract class NativeImageMixin implements FontSheets.Packed, SpriteImages.Releasable {

    @Shadow
    @Final
    private NativeImage.Format format;
    @Shadow
    @Final
    private int width;
    @Shadow
    @Final
    private int height;
    @Shadow
    @Final
    @Mutable
    private boolean useStbFree;
    @Shadow
    private long pixels;

    @Shadow
    public abstract void close();

    @Unique
    private FontSheets.Png sneakyavclient$png;
    @Unique
    private SpriteImages.Origin sneakyavclient$origin;
    @Unique
    private boolean sneakyavclient$released;

    @Override
    public FontSheets.Png sneakyavclient$png() {
        return sneakyavclient$png;
    }

    @Override
    public void sneakyavclient$png(FontSheets.Png png) {
        sneakyavclient$png = png;
    }

    @Override
    public void sneakyavclient$origin(SpriteImages.Origin origin) {
        sneakyavclient$origin = origin;
    }

    @Override
    public SpriteImages.Origin sneakyavclient$origin() {
        return sneakyavclient$origin;
    }

    @Override
    public synchronized void sneakyavclient$release() {
        if (sneakyavclient$origin == null || pixels == 0) return;
        close();
        sneakyavclient$released = true;
    }

    /** Most of what touches the pixels asks this first. */
    @Inject(method = "checkAllocated", at = @At("HEAD"))
    private void sneakyavclient$again(CallbackInfo ci) {
        if (pixels == 0 && sneakyavclient$released) sneakyavclient$read();
    }

    /** These don't. */
    @Inject(method = {"getLuminanceOrAlpha", "getPixelBytes", "getPointer"}, at = @At("HEAD"))
    private void sneakyavclient$again(CallbackInfoReturnable<?> cir) {
        if (pixels == 0 && sneakyavclient$released) sneakyavclient$read();
    }

    @Unique
    private synchronized void sneakyavclient$read() {
        if (pixels != 0 || !sneakyavclient$released) return;
        NativeImage image = SpriteImages.read(sneakyavclient$origin, format, width, height);
        NativeImageMixin from = (NativeImageMixin) (Object) image;
        useStbFree = from.useStbFree;
        pixels = from.pixels;
        from.pixels = 0; // this image's now
        sneakyavclient$released = false;
    }

    /** To others it's as open as before. */
    @Inject(method = "isClosed", at = @At("HEAD"), cancellable = true)
    private void sneakyavclient$open(CallbackInfoReturnable<Boolean> cir) {
        if (sneakyavclient$released) cir.setReturnValue(false);
    }

    /** Closed for good. */
    @Inject(method = "close", at = @At("HEAD"))
    private void sneakyavclient$closed(CallbackInfo ci) {
        sneakyavclient$released = false;
    }
}
