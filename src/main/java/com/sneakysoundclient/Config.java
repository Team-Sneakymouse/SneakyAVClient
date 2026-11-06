package com.sneakysoundclient;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** config/sneakysoundclient.properties; written with defaults on first start. */
public final class Config {

    public static int karaokeLatencyMs = 160; // voice chat's 100 ms start buffer + our 40 ms lead + about 20 ms of device output

    public static void load() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("sneakysoundclient.properties");
        Properties props = new Properties();
        try {
            if (Files.exists(file)) {
                try (Reader r = Files.newBufferedReader(file)) {
                    props.load(r);
                }
            }
            karaokeLatencyMs = Integer.parseInt(props.getProperty("karaoke-latency-ms", "160").trim());
            props.setProperty("karaoke-latency-ms", Integer.toString(karaokeLatencyMs));
            Files.createDirectories(file.getParent());
            try (Writer w = Files.newBufferedWriter(file)) {
                props.store(w, "SneakySoundClient: karaoke-latency-ms = your audio output latency, used to line vocals up with the track");
            }
        } catch (IOException | NumberFormatException e) {
            SneakySoundClient.LOGGER.warn("Could not load {}: {}", file, e.toString());
        }
    }
}
