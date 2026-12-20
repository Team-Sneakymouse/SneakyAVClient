package com.sneakyav.client.audio;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.nio.file.Path;

/** The game and voice chat, for the {@link VoiceEngine}. */
final class GameSurroundings implements VoiceEngine.Surroundings {

    private static volatile long tickedAt = System.nanoTime();
    private static final long LOOK_NANOS = 1_000_000_000L;
    private long laterAt;
    private long later;

    /**
     * Every client tick, on the client thread: where the entities are that voices play on. One that isn't loaded any
     * more keeps its last place: the server says where it goes from there.
     */
    static void tick(VoiceEngine engine) {
        tickedAt = System.nanoTime();
        var level = Minecraft.getInstance().level;
        if (level == null) return;
        for (int id : engine.watched()) {
            Entity entity = level.getEntity(id);
            if (entity != null) engine.entityAt(id, new double[] {entity.getX(), entity.getEyeY(), entity.getZ()});
        }
    }

    /** The server times the change from voice chat for its usual buffer: a player with another one hears it that much later. */
    @Override
    public Long serverOffset() {
        if (!AudioModule.CLOCK.isSynced()) return null;
        long now = nanoTime();
        if (laterAt == 0 || now - laterAt > LOOK_NANOS) {
            VoiceOutput output = VoiceOutput.get();
            later = output == null ? 0 : output.laterThanUsualNanos();
            laterAt = now;
        }
        return AudioModule.CLOCK.offset() - later;
    }

    @Override
    public int ping() {
        return AudioModule.CLOCK.pingMillis();
    }

    @Override
    public String device() {
        VoiceOutput output = VoiceOutput.get();
        if (output == null) return null;
        String theirs = output.device();
        return theirs != null ? theirs : Minecraft.getInstance().options.soundDevice().get();
    }

    @Override
    public AudioType audioType() {
        VoiceOutput output = VoiceOutput.get();
        return output == null ? AudioType.NORMAL : output.audioType();
    }

    @Override
    public Speaker open(String device, AudioType type) {
        return AlSpeaker.open(device, type);
    }

    @Override
    public float volume(String slider) {
        VoiceOutput output = VoiceOutput.get();
        return output == null ? 0f : output.volume(slider);
    }

    /** From the player's head, as voice chat does with {@link Ears}: a frame old at most. */
    @Override
    public float[] listener() {
        Ears.Pose ears = Ears.now();
        if (ears == null || Minecraft.getInstance().level == null) return null;
        Vec3 at = ears.position();
        Vector3fc forward = ears.forward();
        Vector3fc up = ears.up();
        return new float[] {(float) at.x, (float) at.y, (float) at.z, forward.x(), forward.y(), forward.z(), up.x(), up.y(), up.z()};
    }

    @Override
    public int listening() {
        Ears.Pose ears = Ears.now();
        return ears == null ? -1 : ears.entity().getId();
    }

    @Override
    public ClipStream.Source file(String hash) {
        return new ClipStream.Source() {
            private boolean held;

            @Override
            public Path open() {
                Path file = AudioModule.cache.hold(hash);
                held = file != null;
                return file;
            }

            @Override
            public void close() {
                if (held) AudioModule.cache.release(hash);
                held = false;
            }
        };
    }

    @Override
    public boolean metering(String slider) {
        return Meters.watched || !HeardSliders.live().heard(slider);
    }

    @Override
    public void heard(String slider, float peak, long atNanos) {
        HeardSliders.live().add(slider);
        if (Meters.watched) Meters.LIVE.add(Meters.sound(slider), peak, atNanos);
    }

    @Override
    public long ticked() {
        return tickedAt;
    }

    @Override
    public void send(Object connection, byte[] message) {
        AudioModule.sendOn(connection, message);
    }
}
