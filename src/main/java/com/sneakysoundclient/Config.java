package com.sneakysoundclient;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

/** config/sneakysoundclient.properties; written with defaults on first start. */
public final class Config {

    public static int karaokeLatencyMs = 160; // voice chat's 100 ms start buffer + our 40 ms lead + about 20 ms of device output

    /** Folders searched for songs before downloading them: config/sneakysoundclient-music-folders.txt. */
    public static List<Path> musicFolders = List.of();

    private static final String FOLDERS_TEMPLATE = """
            # Folders where you already keep songs the server plays, one per line, for example:
            # C:\\Users\\you\\Music\\Lords of Minecraft
            # A song found here with exactly the server's file (same bytes) plays from here instead of being downloaded.
            # Subfolders are searched too. Nothing here is ever changed. Takes effect when the game starts.
            """;

    public static void load() {
        Path folders = FabricLoader.getInstance().getConfigDir().resolve("sneakysoundclient-music-folders.txt");
        try {
            if (!Files.exists(folders)) {
                Files.createDirectories(folders.getParent());
                Files.writeString(folders, FOLDERS_TEMPLATE);
            }
            musicFolders = MusicFolders.parse(Files.readAllLines(folders));
        } catch (IOException e) {
            SneakySoundClient.LOGGER.warn("Could not read {}: {}", folders, e.toString());
        }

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
