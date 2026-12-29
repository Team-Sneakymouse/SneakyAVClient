package com.sneakyav.client.relief.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.blaze3d.platform.NativeImage;
import com.sneakyav.client.relief.FontSheets;
import net.minecraft.client.gui.font.providers.BitmapProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Loads a bitmap font: its image is read, measured letter by letter, and then let go. Its size stays known. */
@Mixin(BitmapProvider.Definition.class)
abstract class BitmapFontMixin {

    // One of these two is there; without either, fonts are loaded as Minecraft does
    @WrapOperation(method = "load", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;read(Ljava/io/InputStream;)Lcom/mojang/blaze3d/platform/NativeImage;"), require = 0)
    private NativeImage sneakyavclient$read(InputStream in, Operation<NativeImage> read, @Share("sheet") LocalRef<NativeImage> sheet) throws IOException {
        if (!FontSheets.ON) return read.call(in);
        byte[] png = in.readAllBytes();
        return sneakyavclient$keep(png, read.call(new ByteArrayInputStream(png)), sheet);
    }

    /** 26.2. The format is RGBA, as {@link FontSheets} reads it again. */
    @WrapOperation(method = "load", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/platform/NativeImage;read(Lcom/mojang/blaze3d/platform/NativeImage$Format;Ljava/io/InputStream;)Lcom/mojang/blaze3d/platform/NativeImage;"), require = 0)
    private NativeImage sneakyavclient$read(NativeImage.Format format, InputStream in, Operation<NativeImage> read, @Share("sheet") LocalRef<NativeImage> sheet) throws IOException {
        if (!FontSheets.ON || format != NativeImage.Format.RGBA) return read.call(format, in);
        byte[] png = in.readAllBytes();
        return sneakyavclient$keep(png, read.call(format, new ByteArrayInputStream(png)), sheet);
    }

    @Unique
    private static NativeImage sneakyavclient$keep(byte[] png, NativeImage image, LocalRef<NativeImage> sheet) {
        ((FontSheets.Packed) (Object) image).sneakyavclient$png(FontSheets.Png.of(png));
        sheet.set(image);
        return image;
    }

    @Inject(method = "load", at = @At("RETURN"))
    private void sneakyavclient$measured(CallbackInfoReturnable<?> info, @Share("sheet") LocalRef<NativeImage> sheet) {
        if (sheet.get() != null) sheet.get().close();
    }
}
