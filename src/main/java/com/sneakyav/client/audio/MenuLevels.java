package com.sneakyav.client.audio;

import com.sneakyav.client.audio.voice.PlayerVolumes;
import com.sneakyav.client.audio.voice.SoundVolumes;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;

import java.util.UUID;

/**
 * Voice chat's side of the {@link Meters}: it keeps the level of what it played last for every player and category,
 * before any volume, and only for what is within range. Read every tick while the menu is open, with the volumes and
 * the distance applied here. Client thread only.
 */
final class MenuLevels {

    /** What voice chat reports when nothing came for a moment. */
    private static final double SILENT_DB = -127;
    /** Voice chat's usual output buffer: what it has just been given is heard this much later. */
    private static final long BUFFERED_NANOS = 100_000_000L;

    private MenuLevels() {
    }

    /** {@code people} and {@code sounds} may each be null. */
    static void poll(PlayerVolumes people, SoundVolumes sounds) {
        VoiceOutput output = VoiceOutput.get();
        long at = System.nanoTime() + BUFFERED_NANOS + (output == null ? 0 : output.laterThanUsualNanos());
        if (people != null) players(people, at);
        if (sounds == null) return;
        double overall = GroupVolumes.played(sounds.overallVolume());
        for (String category : sounds.categories()) {
            double db = sounds.categoryLevel(category);
            if (db > SILENT_DB) add(Meters.sound(category), db, GroupVolumes.played(sounds.categoryVolume(category)) * overall, at);
        }
    }

    private static void players(PlayerVolumes voice, long at) {
        double overall = GroupVolumes.played(voice.overallVolume());
        UUID ownGroup = voice.ownGroup();
        for (PlayerVolumes.Account account : voice.players()) {
            double db = voice.playerLevel(account.id());
            if (!(db > SILENT_DB)) continue;
            boolean together = ownGroup != null && ownGroup.equals(account.group());
            double near = voice.nearness(account.id(), together ? 1 : nearness(account.id(), voice.range()));
            add(Meters.player(account.id()), db, GroupVolumes.played(voice.playerVolume(account.id())) * overall * near, at);
        }
    }

    private static void add(String key, double db, double gain, long at) {
        Meters.LIVE.add(key, Math.pow(10, db / 20) * gain, at);
    }

    /** As voice chat fades a voice with distance: in a straight line to nothing at its range. */
    private static double nearness(UUID id, double range) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null || minecraft.level == null || range <= 0) return 1;
        Player other = minecraft.level.getPlayerByUUID(id);
        return other == null ? 1 : Math.clamp(1 - other.distanceTo(minecraft.player) / range, 0, 1);
    }
}
