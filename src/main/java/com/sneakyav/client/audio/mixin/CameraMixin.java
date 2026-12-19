package com.sneakyav.client.audio.mixin;

import com.sneakyav.client.audio.Ears;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
abstract class CameraMixin {

    @Inject(method = "update", at = @At("RETURN"))
    private void sneakyavclient$ears(DeltaTracker time, CallbackInfo info) {
        Ears.update(time);
    }
}
