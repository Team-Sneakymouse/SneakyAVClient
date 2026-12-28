package com.sneakyav.client.voice;

import com.sneakyav.client.audio.voice.PlayerVolumes;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.AbstractClientPlayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Our own voice chat's players, for the audio menu. The volumes are kept by account, for every server. */
final class VoicePlayers implements PlayerVolumes {
    private final VoiceClient voice;

    VoicePlayers(VoiceClient voice) {
        this.voice = voice;
    }

    @Override
    public boolean playersSupported() {
        return true;
    }

    /** Those in the tab list, around you, or heard: a tab list plugin may list some under other ids, or not at all. */
    @Override
    public List<Account> players() {
        Minecraft minecraft = Minecraft.getInstance();
        Map<UUID, String> names = new LinkedHashMap<>();
        voice.heardPlayers().forEach(id -> names.put(id, "Someone you hear"));
        if (minecraft.level != null) for (AbstractClientPlayer p : minecraft.level.players()) names.put(p.getUUID(), p.getGameProfile().name());
        ClientPacketListener connection = minecraft.getConnection();
        if (connection != null) for (PlayerInfo info : connection.getOnlinePlayers()) {
            if (!info.getProfile().name().isBlank()) names.put(info.getProfile().id(), info.getProfile().name());
        }
        if (minecraft.player != null) names.remove(minecraft.player.getUUID());
        List<Account> accounts = new ArrayList<>();
        names.forEach((id, name) -> accounts.add(new Account(id, name, null)));
        return accounts;
    }

    @Override
    public double playerVolume(UUID player) {
        return voice.settings.volumeOf(player);
    }

    @Override
    public void playerVolume(UUID player, String name, double volume) {
        voice.settings.volumeOf(player, (float) volume);
    }

    @Override
    public void savePlayers() {
        voice.settings.save();
    }

    @Override
    public double range() {
        return voice.range();
    }

    @Override
    public UUID ownGroup() {
        return null;
    }

    @Override
    public boolean talking(UUID player) {
        return voice.levelOf(player) > Level.SILENT;
    }

    @Override
    public double playerLevel(UUID player) {
        float db = voice.levelOf(player);
        return db > Level.SILENT ? db : -127;
    }

    @Override
    public double nearness(UUID player, double byDistance) {
        return voice.nearness(player);
    }

    @Override
    public boolean playerLevels() {
        return true;
    }

    @Override
    public double overallVolume() {
        return voice.deafened() ? 0 : voice.settings.volume;
    }
}
