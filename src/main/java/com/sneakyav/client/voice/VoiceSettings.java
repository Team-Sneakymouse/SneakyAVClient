package com.sneakyav.client.voice;

import com.sneakyav.client.audio.GroupVolumes;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The player's voice settings, in config/sneakyavclient-voice.properties. Read by every thread, changed by the client's. */
final class VoiceSettings {
    static final float QUIETEST_MIC = -12, LOUDEST_MIC = 24, LEAST_THRESHOLD = -70, MOST_THRESHOLD = -15;
    /** The highest volume of a voice, and of everyone's. */
    static final float LOUDEST = (float) GroupVolumes.MAX;
    private static final String PLAYER = "player-volume.", SOUND = "sound-volume.";

    /** The microphone's name, empty = the system's default. */
    volatile String microphone = "";
    /** Talk by key rather than by voice. */
    volatile boolean pushToTalk;
    /** How loud, in dB, counts as talking. */
    volatile float threshold = -45;
    /** The microphone turned up or down, in dB. */
    volatile float micVolume;
    /** Everyone's voices, 0 to {@link #LOUDEST}. */
    volatile float volume = 1;
    /** Take noise out of the microphone's sound. */
    volatile boolean suppressNoise = true;
    /** Voices and sounds are muffled by walls, and echo in rooms. */
    volatile boolean acoustics = true;
    /** The voices of single players, 0 to {@link #LOUDEST}; those not in it are at 1. */
    private final Map<UUID, Float> players = new ConcurrentHashMap<>();
    /** The server's sounds by their slider's id, 0 to {@link #LOUDEST}; those not in it are at 1. */
    private final Map<String, Float> sounds = new ConcurrentHashMap<>();
    volatile boolean muted;
    /** Servers, as host:port, where the player turned the microphone on. It stays closed on any other. */
    volatile Set<String> servers = Set.of();
    volatile boolean deafened;

    private final Path file;

    VoiceSettings(Path file) {
        this.file = file;
    }

    void load() {
        if (!Files.exists(file)) return;
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(file)) {
            p.load(in);
        } catch (IOException | IllegalArgumentException e) {
            LoggerFactory.getLogger("SneakyAV").warn("Could not read {}: {}", file, e.toString());
            return;
        }
        microphone = p.getProperty("microphone", "");
        pushToTalk = Boolean.parseBoolean(p.getProperty("push-to-talk"));
        threshold = number(p, "threshold-db", threshold, LEAST_THRESHOLD, MOST_THRESHOLD);
        micVolume = number(p, "microphone-volume-db", micVolume, QUIETEST_MIC, LOUDEST_MIC);
        volume = number(p, "voices-volume", volume, 0, LOUDEST);
        suppressNoise = Boolean.parseBoolean(p.getProperty("suppress-noise", "true"));
        acoustics = Boolean.parseBoolean(p.getProperty("walls-and-echo", "true"));
        for (String key : p.stringPropertyNames()) {
            if (key.startsWith(SOUND)) soundVolume(key.substring(SOUND.length()), number(p, key, 1, 0, Float.MAX_VALUE));
            if (!key.startsWith(PLAYER)) continue;
            try {
                volumeOf(UUID.fromString(key.substring(PLAYER.length())), number(p, key, 1, 0, Float.MAX_VALUE));
            } catch (IllegalArgumentException e) {
                // not a player
            }
        }
        muted = Boolean.parseBoolean(p.getProperty("muted"));
        servers = Set.of(p.getProperty("microphone-servers", "").lines().filter(s -> !s.isBlank()).distinct().toArray(String[]::new));
        deafened = Boolean.parseBoolean(p.getProperty("deafened"));
    }

    float volumeOf(UUID player) {
        return player == null ? 1 : players.getOrDefault(player, 1f);
    }

    void volumeOf(UUID player, float volume) {
        if (volume == 1 || !(volume >= 0)) players.remove(player);
        else players.put(player, Math.min(volume, LOUDEST));
    }

    float soundVolume(String slider) {
        return sounds.getOrDefault(slider, 1f);
    }

    void soundVolume(String slider, float volume) {
        if (volume == 1 || !(volume >= 0)) sounds.remove(slider);
        else sounds.put(slider, Math.min(volume, LOUDEST));
    }

    private static float number(Properties p, String key, float otherwise, float least, float most) {
        try {
            float n = Float.parseFloat(p.getProperty(key, "").trim());
            return n >= least && n <= most ? n : otherwise;
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    void save() {
        Properties p = new Properties();
        p.setProperty("microphone", microphone);
        p.setProperty("push-to-talk", Boolean.toString(pushToTalk));
        p.setProperty("threshold-db", Float.toString(threshold));
        p.setProperty("microphone-volume-db", Float.toString(micVolume));
        p.setProperty("voices-volume", Float.toString(volume));
        p.setProperty("suppress-noise", Boolean.toString(suppressNoise));
        p.setProperty("walls-and-echo", Boolean.toString(acoustics));
        players.forEach((player, volume) -> p.setProperty(PLAYER + player, Float.toString(volume)));
        sounds.forEach((slider, volume) -> p.setProperty(SOUND + slider, Float.toString(volume)));
        p.setProperty("muted", Boolean.toString(muted));
        p.setProperty("microphone-servers", String.join("\n", servers));
        p.setProperty("deafened", Boolean.toString(deafened));
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer out = Files.newBufferedWriter(temp)) {
                p.store(out, "SneakyAVClient voice chat");
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LoggerFactory.getLogger("SneakyAV").warn("Could not save {}: {}", file, e.toString());
        }
    }
}
