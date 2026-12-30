package com.sneakyav.client.iris.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import com.sneakyav.client.SneakyAVClient;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Iris draws what throws shadows by itself, before the frame, without Fabric's event: creatures join its entities here. Not
 * required: with an Iris that is built differently they throw no shadow.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.shadows.ShadowRenderer", remap = false)
abstract class ShadowRendererMixin {

    @Shadow
    @Final
    private SubmitNodeStorage submitNodeStorage;

    /** What the shader pack wants. */
    @Shadow
    @Final
    private boolean shouldRenderEntities;

    @Inject(method = "renderEntities", at = @At("RETURN"), require = 0)
    private void sneakyavclient$creatures(CallbackInfoReturnable<Integer> cir, @Local(argsOnly = true) PoseStack stack, @Local(argsOnly = true) Frustum frustum,
                                          @Local(argsOnly = true, ordinal = 0) double x, @Local(argsOnly = true, ordinal = 1) double y, @Local(argsOnly = true, ordinal = 2) double z) {
        if (shouldRenderEntities) SneakyAVClient.shadows(submitNodeStorage, stack, new Vec3(x, y, z), frustum);
    }
}
