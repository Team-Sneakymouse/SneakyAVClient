package com.sneakysoundclient;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.nio.file.Path;

/** The game and voice chat, for the {@link VoiceEngine}. */
final class GameSurroundings implements VoiceEngine.Surroundings {

    /** Every client tick, on the client thread: where the entities are that voices play on. */
    static void tick(VoiceEngine engine) {
        var level = Minecraft.getInstance().level;
        for (int id : engine.watched()) {
            Entity entity = level == null ? null : level.getEntity(id);
            engine.entityAt(id, entity == null ? null : new double[] {entity.getX(), entity.getEyeY(), entity.getZ()});
        }
    }

    @Override
    public Long serverOffset() {
        return SneakySoundClient.CLOCK.isSynced() ? SneakySoundClient.CLOCK.offset() : null;
    }

    @Override
    public float volume(String slider) {
        VoiceOutput output = VoiceOutput.get();
        return output == null ? 0f : output.volume(slider);
    }

    /** As voice chat does, from the camera as it last was: a frame old at most, whichever thread asks. */
    @Override
    public float[] listener() {
        Minecraft game = Minecraft.getInstance();
        if (game.level == null || game.gameRenderer == null) return null;
        Camera camera = game.gameRenderer.mainCamera();
        if (camera == null || !camera.isInitialized()) return null;
        Vec3 at = camera.position();
        Vector3fc forward = camera.forwardVector();
        Vector3fc up = camera.upVector();
        return new float[] {(float) at.x, (float) at.y, (float) at.z, forward.x(), forward.y(), forward.z(), up.x(), up.y(), up.z()};
    }

    @Override
    public ClipStream.Source file(String hash) {
        return new ClipStream.Source() {
            private boolean held;

            @Override
            public Path open() {
                Path file = SneakySoundClient.cache.hold(hash);
                held = file != null;
                return file;
            }

            @Override
            public void close() {
                if (held) SneakySoundClient.cache.release(hash);
                held = false;
            }
        };
    }

    @Override
    public void send(Object connection, byte[] message) {
        SneakySoundClient.sendOn(connection, message);
    }
}
