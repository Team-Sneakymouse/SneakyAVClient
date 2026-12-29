package com.sneakyav.client.relief.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.blaze3d.platform.NativeImage;
import com.sneakyav.client.relief.FontSheets;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;

/** A bitmap font's image and its copy on the graphics card, which letters are copied from into the font texture. */
@Mixin(targets = "net.minecraft.client.gui.font.providers.BitmapProvider$ImageDataHolder")
abstract class FontSheetMixin implements FontSheets.GpuCopy {

    @Shadow
    @Final
    private NativeImage image;

    /** By reflection: 26.4 moved its type to another package, and one jar runs on 26.2 to 26.4. */
    @Unique
    private static Field sneakyavclient$copy;

    @WrapOperation(method = "gpuData", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;getPixelBytes()Ljava/nio/ByteBuffer;"))
    private ByteBuffer sneakyavclient$unpack(NativeImage image, Operation<ByteBuffer> pixels, @Share("decoded") LocalRef<NativeImage> decoded) {
        NativeImage again = FontSheets.unpack(image);
        if (again == null) return pixels.call(image);
        decoded.set(again);
        return pixels.call(again);
    }

    @Inject(method = "gpuData", at = @At("RETURN"))
    private void sneakyavclient$copied(CallbackInfoReturnable<?> info, @Share("decoded") LocalRef<NativeImage> decoded) {
        if (decoded.get() != null) decoded.get().close();
        if (((FontSheets.Packed) (Object) image).sneakyavclient$png() != null) {
            FontSheets.used(this, 4L * image.getWidth() * image.getHeight());
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void sneakyavclient$close(CallbackInfo info) {
        FontSheets.gone(this);
    }

    @Override
    public void sneakyavclient$free() {
        try {
            if (sneakyavclient$copy == null) {
                Field field = getClass().getDeclaredField("gpuBuffer");
                field.setAccessible(true);
                sneakyavclient$copy = field;
            }
            AutoCloseable copy = (AutoCloseable) sneakyavclient$copy.get(this);
            sneakyavclient$copy.set(this, null);
            if (copy != null) copy.close();
        } catch (Exception e) {
            throw new IllegalStateException("The graphics copy of a font image couldn't be freed", e);
        }
    }
}
