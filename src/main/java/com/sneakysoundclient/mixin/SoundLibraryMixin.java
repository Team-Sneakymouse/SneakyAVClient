package com.sneakysoundclient.mixin;

import com.mojang.blaze3d.audio.Library;
import com.sneakysoundclient.SoundDeviceHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tells the voices when Minecraft opens its sound device and when it's about to close it. Nothing here may change or
 * stop Minecraft's own sound: the hooks only look on, throw nothing, and are only used if both are in place
 * ({@link HooksPlugin}).
 */
@Mixin(Library.class)
abstract class SoundLibraryMixin {

    @Inject(method = "init", at = @At("TAIL"))
    private void sneakysoundclient$opened(CallbackInfo info) {
        SoundDeviceHooks.opened();
    }

    @Inject(method = "cleanup", at = @At("HEAD"))
    private void sneakysoundclient$closing(CallbackInfo info) {
        SoundDeviceHooks.closing();
    }
}
