package com.sneakyav.client.audio;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * Where the player hears from: their own head, whatever the camera does, so third person and camera scenes sound the
 * same as first person. The server sends sound by where the player is, too. A spectator hears from whoever they watch.
 */
public final class Ears {

    /** Of one frame. {@code entity} is whose head it is. */
    public record Pose(Entity entity, Vec3 position, Vector3fc forward, Vector3fc up, float yRot) {
    }

    private static volatile Pose pose;

    private Ears() {
    }

    /** Every frame, as the game has moved its camera: sound threads get a whole pose, never one half changed by a tick. */
    public static void update(DeltaTracker time) {
        Minecraft game = Minecraft.getInstance();
        LocalPlayer player = game.player;
        if (player == null) {
            pose = null;
            return;
        }
        Entity watched = game.getCameraEntity();
        Entity head = player.isSpectator() && watched != null ? watched : player;
        float part = time.getGameTimeDeltaPartialTick(true);
        if (head instanceof LivingEntity sleeper && sleeper.isSleeping()) { // as the game shows it: up from the pillow
            Direction bed = sleeper.getBedOrientation();
            pose = of(head, head.getEyePosition(part), 0, bed == null ? 0 : bed.toYRot() - 180);
            return;
        }
        pose = of(head, head.getEyePosition(part), head.getViewXRot(part), head.getViewYRot(part));
    }

    /** The last frame's, or null outside a world. Any thread. */
    public static Pose now() {
        return pose;
    }

    /** Turned as the game turns its first person camera. */
    static Pose of(Entity entity, Vec3 eyes, float xRot, float yRot) {
        Quaternionf turn = new Quaternionf().rotationYXZ((float) Math.PI - (float) Math.toRadians(yRot), (float) -Math.toRadians(xRot), 0);
        return new Pose(entity, eyes, new Vector3f(0, 0, -1).rotate(turn), new Vector3f(0, 1, 0).rotate(turn), yRot);
    }
}
