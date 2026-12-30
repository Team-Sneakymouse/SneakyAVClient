package com.sneakyav.client.relief.sheet.mixin;

import com.sneakyav.client.relief.sheet.ItemSheet;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureAtlas.class)
abstract class SheetAtlasMixin {

    @Shadow
    @Final
    private Identifier location;

    @Inject(method = "upload", at = @At("HEAD"), cancellable = true)
    private void sneakyavclient$upload(SpriteLoader.Preparations preparations, CallbackInfo ci) {
        if (!ItemSheet.ON || !location.equals(TextureAtlas.LOCATION_ITEMS)) return;
        ItemSheet.upload((TextureAtlas) (Object) this, preparations);
        ci.cancel();
    }

    @Inject(method = "clearTextureData", at = @At("HEAD"))
    private void sneakyavclient$clear(CallbackInfo ci) {
        ItemSheet.clear((TextureAtlas) (Object) this);
    }

    @Inject(method = "cycleAnimationFrames", at = @At("HEAD"))
    private void sneakyavclient$frames(CallbackInfo ci) {
        ItemSheet.frames((TextureAtlas) (Object) this);
    }
}
