package com.sneakysoundclient;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Properties;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** config/sneakysoundclient.properties; written with defaults on first start. */
public final class Config {

    public static volatile int karaokeLatencyMs = 160; // voice chat's 100 ms start buffer + our 40 ms lead + about 20 ms of device output

    private static final String COMMENT = "SneakySoundClient: karaoke-latency-ms = your audio output latency, used to line vocals up with the track";

    /** Folders searched for songs before downloading them: config/sneakysoundclient-music-folders.txt. */
    public static List<Path> musicFolders = List.of();

    private static final String FOLDERS_TEMPLATE = """
            # Folders where you already keep songs the server plays, one per line, for example:
            # C:\\Users\\you\\Music\\Lords of Minecraft
            # A song found here with exactly the server's file (same bytes) plays from here instead of being downloaded.
            # Subfolders are searched too. Nothing in them is ever changed. What you edit here takes effect when the game starts.
            """;

    private static Path foldersFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("sneakysoundclient-music-folders.txt");
    }

    private static Path propertiesFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("sneakysoundclient.properties");
    }

    public static void load() {
        Path folders = foldersFile();
        try {
            if (!Files.exists(folders)) {
                Files.createDirectories(folders.getParent());
                Files.writeString(folders, FOLDERS_TEMPLATE);
            }
            musicFolders = MusicFolders.parse(Files.readAllLines(folders));
        } catch (IOException e) {
            SneakySoundClient.LOGGER.warn("Could not read {}: {}", folders, e.toString());
        }

        Path file = propertiesFile();
        try {
            Properties props = read(file);
            karaokeLatencyMs = Integer.parseInt(props.getProperty("karaoke-latency-ms", "160").trim());
            props.setProperty("karaoke-latency-ms", Integer.toString(karaokeLatencyMs));
            store(file, props);
        } catch (IOException | NumberFormatException e) {
            SneakySoundClient.LOGGER.warn("Could not load {}: {}", file, e.toString());
        }
    }

    private static Properties read(Path file) throws IOException {
        Properties props = new Properties();
        if (Files.exists(file)) {
            try (Reader r = Files.newBufferedReader(file)) {
                props.load(r);
            } catch (IllegalArgumentException e) { // a broken \\u escape: the file is left as it is
                throw new IOException(e.getMessage(), e);
            }
        }
        return props;
    }

    private static void store(Path file, Properties props) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try (Writer w = Files.newBufferedWriter(temp)) {
            props.store(w, COMMENT);
        }
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** A delay set but not written yet. Client thread only. */
    private static boolean latencyUnsaved;

    /** Takes effect at once; {@link #saveKaraokeLatency} keeps it. */
    static void karaokeLatency(int ms) {
        karaokeLatencyMs = ms;
        latencyUnsaved = true;
    }

    static void saveKaraokeLatency() {
        saveKaraokeLatency(Config::propertiesFile);
    }

    static void saveKaraokeLatency(Supplier<Path> file) {
        if (!latencyUnsaved) return;
        try {
            storeKaraokeLatency(file.get(), karaokeLatencyMs);
            latencyUnsaved = false; // only now: a write that failed is tried again
        } catch (IOException e) {
            SneakySoundClient.LOGGER.warn("Could not save the headphone delay: {}", e.toString());
        }
    }

    static void storeKaraokeLatency(Path file, int ms) throws IOException {
        Properties props = read(file);
        props.setProperty("karaoke-latency-ms", Integer.toString(ms));
        store(file, props);
    }

    /**
     * Changes the music folder list file and takes its folders into use. Returns them. A file that can't be read is
     * left as it is.
     */
    static List<Path> changeMusicFolders(UnaryOperator<List<String>> change) throws IOException {
        musicFolders = editFolders(foldersFile(), change);
        SneakySoundClient.cache.folders(new MusicFolders(musicFolders));
        return musicFolders;
    }

    static List<Path> editFolders(Path file, UnaryOperator<List<String>> change) throws IOException {
        List<String> lines = Files.exists(file) ? Files.readAllLines(file) : FOLDERS_TEMPLATE.lines().toList();
        List<String> next = change.apply(lines);
        if (!next.equals(lines)) {
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(temp, next);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        return MusicFolders.parse(next);
    }
}
