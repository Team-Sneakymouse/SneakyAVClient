package com.sneakyav.client.audio;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.sneakyav.client.audio.MixerModel.Entry;
import com.sneakyav.client.audio.MixerModel.Header;
import com.sneakyav.client.audio.MixerModel.Row;
import com.sneakyav.client.audio.voice.PlayerVolumes;
import com.sneakyav.client.audio.voice.SoundVolumes;
import com.sneakyav.client.audio.voice.VoiceChat;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;

/**
 * The volume behind every row of the Players and Server sounds tabs. Players are the volumes
 * of the voice chat in use ({@link PlayerVolumes}), ungrouped sounds too ({@link SoundVolumes}); a group's volume and its
 * sliders' shares are ours (see {@link GroupVolumes}), the same for both voice chats, which get the result. In Simple Voice
 * Chat a grouped slider moved in its own screen while that screen is open is followed, and put
 * back at any other time. The file is SneakyVoiceMixer's, which this
 * replaces, plus what muted rows go back to. Client thread only.
 */
final class MixerVolumes {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    /** New sliders can turn up several ticks running, so the file is written once nothing has changed for this long. */
    private static final long SETTLE_NANOS = 1_000_000_000L;
    /** How long to wait before trying again after the file couldn't be written. */
    private static final long RETRY_NANOS = 10_000_000_000L;

    /** The file's shape. */
    private static final class Saved {
        Map<String, Double> groups = new HashMap<>();
        Map<String, Double> shares = new HashMap<>();
        Map<String, Double> muted = new HashMap<>();
    }

    private static GroupVolumes volumes;
    /** When to write our file; 0 when there is nothing to write. */
    private static long writeAt;

    private MixerVolumes() {
    }

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("sneakyvoicemixer.json");
    }

    private static GroupVolumes volumes() {
        if (volumes == null) volumes = read(file());
        return volumes;
    }

    static GroupVolumes read(Path file) {
        Saved saved = null;
        try {
            if (Files.exists(file)) saved = GSON.fromJson(Files.readString(file), Saved.class);
        } catch (IOException | JsonParseException e) {
            AudioModule.LOGGER.warn("Couldn't read {}: {}", file, e.toString());
        }
        if (saved == null) saved = new Saved();
        GroupVolumes read = new GroupVolumes(saved.groups, saved.shares);
        read.restoreMuted(saved.muted);
        return read;
    }

    /** Written beside the file and moved over it, so a failed write never leaves half a file. */
    static void write(Path file, GroupVolumes volumes) throws IOException {
        Saved saved = new Saved();
        saved.groups = new HashMap<>(volumes.groups());
        saved.shares = new HashMap<>(volumes.shares());
        saved.muted = new HashMap<>(volumes.muted());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, GSON.toJson(saved));
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        volumes.takeChanged(); // it's all in the file now
    }

    /** Tried again later if it fails. */
    private static void write() {
        try {
            write(file(), volumes());
            writeAt = 0;
        } catch (IOException | RuntimeException e) { // Gson throws its own for what it can't write
            AudioModule.LOGGER.warn("Couldn't write {}: {}", file(), e.toString());
            writeAt = System.nanoTime() + RETRY_NANOS;
        }
    }

    /**
     * Every client tick in a world: gives new sliders a share. While Simple Voice Chat's own screen is open
     * ({@code follow}) a slider moved there keeps its new volume and its share changes to match; at any other time a
     * volume that isn't ours (a stale file, another mod) is put back.
     */
    static void tick(boolean follow) {
        SoundVolumes voice = SoundVolumes.current();
        if (voice == null || !voice.soundsSupported()) return;
        GroupVolumes volumes = volumes();
        for (String slider : voice.categories()) {
            String group = MixerModel.group(slider).mix();
            if (group == null) continue;
            // Not saved to Simple Voice Chat's file here; whatever that file holds, the slider is set from ours again
            // the next time it turns up
            Double set = volumes.sync(group, slider, voice.categoryVolume(slider), follow);
            if (set != null) voice.categoryVolume(slider, set);
        }
        long now = System.nanoTime();
        if (volumes.takeChanged()) writeAt = now + SETTLE_NANOS;
        if (writeAt != 0 && now - writeAt >= 0) write();
    }

    /** The volume the row's slider shows: a group's, a share of its group's, or Simple Voice Chat's own. */
    static double get(Row row) {
        return switch (row) {
            case Header header -> volumes().group(header.mix());
            case Entry entry when entry.player() != null -> playerVolume(PlayerVolumes.current(), entry);
            case Entry entry when entry.mix() != null -> volumes().share(entry.sound());
            case Entry entry -> soundVolume(SoundVolumes.current(), entry);
        };
    }

    /** What a slider in a group really plays at, or the same as {@link #get} for any other row. */
    static double heard(Entry entry) {
        return entry.mix() == null ? get(entry) : volumes().volume(entry.mix(), entry.sound());
    }

    private static double soundVolume(SoundVolumes voice, Entry entry) {
        return voice == null ? 1 : GroupVolumes.played(voice.categoryVolume(entry.sound()));
    }

    /** Voice chat may have gone since the menu was drawn. */
    private static double playerVolume(PlayerVolumes voice, Entry entry) {
        return voice == null ? 1 : GroupVolumes.played(voice.playerVolume(entry.player()));
    }

    /** Takes effect at once; {@link #save} keeps it. */
    static void set(Row row, double volume) {
        SoundVolumes voice = SoundVolumes.current();
        if (volume > 0) volumes().forget(key(row));
        switch (row) {
            case Header header -> {
                volumes().setGroup(header.mix(), volume);
                if (voice == null) return;
                for (String slider : voice.categories()) {
                    // A slider the tick hasn't given a share yet keeps its volume until it has
                    if (header.mix().equals(MixerModel.group(slider).mix()) && volumes().knows(slider)) {
                        voice.categoryVolume(slider, volumes().volume(header.mix(), slider));
                    }
                }
            }
            case Entry entry when entry.player() != null -> setPlayer(PlayerVolumes.current(), entry, volume);
            case Entry entry when entry.mix() != null -> {
                volumes().setShare(entry.sound(), volume);
                if (voice != null) voice.categoryVolume(entry.sound(), volumes().volume(entry.mix(), entry.sound()));
            }
            case Entry entry -> {
                if (voice != null) voice.categoryVolume(entry.sound(), volume);
            }
        }
    }

    /** Voice chat writes the name into its file beside the volume: the account's, never a character's. */
    static void setPlayer(PlayerVolumes voice, Entry entry, double volume) {
        if (voice != null) voice.playerVolume(entry.player(), entry.account(), volume);
    }

    /** The mute button: silent, or back to what it was. Kept at once. */
    static void toggleMute(Row row) {
        double now = get(row);
        if (now > 0) {
            volumes().remember(key(row), now);
            set(row, 0);
        } else {
            set(row, volumes().beforeMute(key(row)));
        }
        save(row);
    }

    /** A slider dragged from {@code from} to the far left is muted too: unmuting goes back there. */
    static void draggedToMute(Row row, double from) {
        if (get(row) <= 0) volumes().remember(key(row), from);
    }

    /** Our voice chat and Simple Voice Chat each have volumes of their own, so also what unmuting goes back to. */
    private static String playerKey(PlayerVolumes voice, Entry entry) {
        return (voice == null || voice instanceof VoiceChat ? "player:" : "own-player:") + entry.player();
    }

    private static String key(Row row) {
        return switch (row) {
            case Header header -> "group:" + header.mix();
            case Entry entry when entry.player() != null -> playerKey(PlayerVolumes.current(), entry);
            case Entry entry when entry.mix() != null || SoundVolumes.current() instanceof VoiceChat -> "slider:" + entry.sound();
            case Entry entry -> "own-slider:" + entry.sound();
        };
    }

    static void save(Row row) {
        if (row instanceof Entry entry && entry.player() != null) {
            PlayerVolumes voice = PlayerVolumes.current();
            if (voice != null) voice.savePlayers();
        } else {
            SoundVolumes voice = SoundVolumes.current();
            if (voice != null) voice.saveCategories();
        }
        if (row instanceof Header || (row instanceof Entry entry && entry.mix() != null)) write();
        else flush(); // what a player or an ungrouped sound goes back to is in our file too
    }

    /** Writes our file now if it's behind. */
    static void flush() {
        if (volumes != null && (volumes.takeChanged() || writeAt != 0)) write();
    }
}
