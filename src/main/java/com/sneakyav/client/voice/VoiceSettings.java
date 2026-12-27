package com.sneakyav.client.voice;

import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.Set;

/** The player's voice settings, in config/sneakyavclient-voice.properties. Read by every thread, changed by the client's. */
final class VoiceSettings {
    static final float QUIETEST_MIC = -12, LOUDEST_MIC = 24, LEAST_THRESHOLD = -70, MOST_THRESHOLD = -15;

    /** The microphone's name, empty = the system's default. */
    volatile String microphone = "";
    /** Talk by key rather than by voice. */
    volatile boolean pushToTalk;
    /** How loud, in dB, counts as talking. */
    volatile float threshold = -45;
    /** The microphone turned up or down, in dB. */
    volatile float micVolume;
    /** Everyone's voices, 0 to 2. */
    volatile float volume = 1;
    volatile boolean muted;
    /** Servers, as the player typed them, where the player turned the microphone on. It stays closed on any other. */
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
        volume = number(p, "voices-volume", volume, 0, 2);
        muted = Boolean.parseBoolean(p.getProperty("muted"));
        servers = Set.of(p.getProperty("microphone-servers", "").lines().filter(s -> !s.isBlank()).distinct().toArray(String[]::new));
        deafened = Boolean.parseBoolean(p.getProperty("deafened"));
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
