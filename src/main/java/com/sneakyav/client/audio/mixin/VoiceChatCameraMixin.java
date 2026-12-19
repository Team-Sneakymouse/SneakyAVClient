package com.sneakyav.client.audio.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.sneakyav.client.audio.Ears;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Simple Voice Chat listens from the camera, and leaves out what is out of range of it: in third person that can be the
 * player's own phone. Here it is given the player's head ({@link Ears}) wherever it asks for the camera. Its own event
 * for this (internal) would make it forget whose head it is, and play what comes from the player as from beside them.
 * A voice chat version that does this elsewhere is left as it is.
 */
@Pseudo
@Mixin(targets = "de.maxhenkel.voicechat.voice.client.camera.CameraTracker", remap = false)
abstract class VoiceChatCameraMixin {

    @WrapOperation(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;position()Lnet/minecraft/world/phys/Vec3;"), require = 0)
    private Vec3 sneakyavclient$position(Camera camera, Operation<Vec3> theirs) {
        Ears.Pose ears = Ears.now();
        return ears == null ? theirs.call(camera) : ears.position();
    }

    @WrapOperation(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;forwardVector()Lorg/joml/Vector3fc;"), require = 0)
    private Vector3fc sneakyavclient$forward(Camera camera, Operation<Vector3fc> theirs) {
        Ears.Pose ears = Ears.now();
        return ears == null ? theirs.call(camera) : ears.forward();
    }

    @WrapOperation(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;upVector()Lorg/joml/Vector3fc;"), require = 0)
    private Vector3fc sneakyavclient$up(Camera camera, Operation<Vector3fc> theirs) {
        Ears.Pose ears = Ears.now();
        return ears == null ? theirs.call(camera) : ears.up();
    }

    @WrapOperation(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;yRot()F"), require = 0)
    private float sneakyavclient$yRot(Camera camera, Operation<Float> theirs) {
        Ears.Pose ears = Ears.now();
        return ears == null ? theirs.call(camera) : ears.yRot();
    }

    @WrapOperation(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;getCameraEntity()Lnet/minecraft/world/entity/Entity;"), require = 0)
    private Entity sneakyavclient$entity(Minecraft game, Operation<Entity> theirs) {
        Ears.Pose ears = Ears.now();
        return ears == null ? theirs.call(game) : ears.entity();
    }
}
