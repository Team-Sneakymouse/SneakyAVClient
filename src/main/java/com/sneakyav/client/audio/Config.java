package com.sneakyav.client.audio;

import com.sneakyav.client.relief.ItemTextures;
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

/** config/sneakyavclient.properties; written with defaults on first start. */
public final class Config {

    /** The most video lines the player wants from screens; 0 = Source (see {@link VideoLimit}). */
    public static volatile int maxVideoLines = 0;

    public static volatile int karaokeLatencyMs = 160; // voice chat's 100 ms start buffer + our 40 ms lead + about 20 ms of device output

    /** Whether the mod downloads and draws the server's creatures, or the server sends their parts as for players without it. */
    public static volatile boolean creatures = true;
    /** Whether this Minecraft version has that part of the mod. */
    public static volatile boolean hasCreatures;

    /** Whether this Minecraft version has our own voice chat. */
    public static volatile boolean hasVoice;

    private static final String COMMENT = "SneakyAVClient: karaoke-latency-ms = your audio output latency, used to line vocals up with the track;"
            + " max-video-lines = the sharpest video screens send you (0 = source, or 1080, 720, 480, 360);"
            + " item-textures = full, smaller or smallest, for less graphics memory;"
            + " download-creatures = true or false: creatures are downloaded once, or sent by the server all the time";

    /** Folders searched for songs before downloading them: config/sneakyavclient-music-folders.txt. */
    public static List<Path> musicFolders = List.of();

    private static final String FOLDERS_TEMPLATE = """
            # Folders where you already keep songs the server plays, one per line, for example:
            # C:\\Users\\you\\Music\\Lords of Minecraft
            # A song found here with exactly the server's file (same bytes) plays from here instead of being downloaded.
            # Subfolders are searched too. Nothing in them is ever changed. What you edit here takes effect when the game starts.
            """;

    private static Path foldersFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("sneakyavclient-music-folders.txt");
    }

    private static Path propertiesFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("sneakyavclient.properties");
    }

    /** What this mod's settings files were called while it was SneakySoundClient. */
    private static final String OLD_NAME = "sneakysoundclient";

    /** Takes over SneakySoundClient's settings, once: a file this mod already has is never replaced, the old ones stay. */
    static void takeOver(Path configDir) {
        for (String file : List.of(".properties", "-music-folders.txt", "-heard-sliders.txt")) {
            Path old = configDir.resolve(OLD_NAME + file), own = configDir.resolve(AudioModule.MOD_ID + file);
            try {
                if (Files.isRegularFile(old) && Files.notExists(own)) Files.copy(old, own);
            } catch (IOException e) {
                AudioModule.LOGGER.warn("Couldn't take over {}: {}", old, e.toString());
            }
        }
    }

    public static void load() {
        takeOver(FabricLoader.getInstance().getConfigDir());
        Path folders = foldersFile();
        try {
            if (!Files.exists(folders)) {
                Files.createDirectories(folders.getParent());
                Files.writeString(folders, FOLDERS_TEMPLATE);
            }
            musicFolders = MusicFolders.parse(Files.readAllLines(folders));
        } catch (IOException e) {
            AudioModule.LOGGER.warn("Could not read {}: {}", folders, e.toString());
        }

        Path file = propertiesFile();
        try {
            Properties props = read(file);
            maxVideoLines = readMaxVideoLines(props);
            props.setProperty("max-video-lines", Integer.toString(maxVideoLines));
            ItemTextures.size = ItemTextures.Size.of(props.getProperty("item-textures", ""));
            props.setProperty("item-textures", ItemTextures.size.id());
            creatures = !"false".equals(props.getProperty("download-creatures", "").trim());
            props.setProperty("download-creatures", Boolean.toString(creatures));
            karaokeLatencyMs = Integer.parseInt(props.getProperty("karaoke-latency-ms", "160").trim());
            props.setProperty("karaoke-latency-ms", Integer.toString(karaokeLatencyMs));
            store(file, props);
        } catch (IOException | NumberFormatException e) {
            AudioModule.LOGGER.warn("Could not load {}: {}", file, e.toString());
        }
    }

    /** The saved video limit; Source if it's missing or not one of the choices. */
    static int readMaxVideoLines(Properties props) {
        try {
            return VideoLimit.valid(Integer.parseInt(props.getProperty("max-video-lines", "0").trim()));
        } catch (NumberFormatException e) {
            return 0;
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
            AudioModule.LOGGER.warn("Could not save the headphone delay: {}", e.toString());
        }
    }

    static void storeKaraokeLatency(Path file, int ms) throws IOException {
        Properties props = read(file);
        props.setProperty("karaoke-latency-ms", Integer.toString(ms));
        store(file, props);
    }

    /** Sets and saves the video limit (0 = Source) and tells the server. Client thread. */
    static void maxVideoLines(int lines) {
        maxVideoLines = VideoLimit.valid(lines);
        try {
            storeMaxVideoLines(propertiesFile(), maxVideoLines);
        } catch (IOException e) {
            AudioModule.LOGGER.warn("Could not save the video quality: {}", e.toString());
        }
        VideoLimit.send();
    }

    /** Sets and saves the size of item textures; {@link ItemTextures#apply} puts it in effect. */
    static void itemTextures(ItemTextures.Size size) {
        ItemTextures.size = size;
        try {
            storeItemTextures(propertiesFile(), size);
        } catch (IOException e) {
            AudioModule.LOGGER.warn("Could not save the item texture size: {}", e.toString());
        }
    }

    static void storeItemTextures(Path file, ItemTextures.Size size) throws IOException {
        Properties props = read(file);
        props.setProperty("item-textures", size.id());
        store(file, props);
    }

    /** Sets and saves whether creatures are downloaded; the next tick puts it in effect. */
    static void creatures(boolean download) {
        creatures = download;
        try {
            Path file = propertiesFile();
            Properties props = read(file);
            props.setProperty("download-creatures", Boolean.toString(download));
            store(file, props);
        } catch (IOException e) {
            AudioModule.LOGGER.warn("Could not save whether creatures are downloaded: {}", e.toString());
        }
    }

    static void storeMaxVideoLines(Path file, int lines) throws IOException {
        Properties props = read(file);
        props.setProperty("max-video-lines", Integer.toString(lines));
        store(file, props);
    }

    /**
     * Changes the music folder list file and takes its folders into use. Returns them. A file that can't be read is
     * left as it is.
     */
    static List<Path> changeMusicFolders(UnaryOperator<List<String>> change) throws IOException {
        musicFolders = editFolders(foldersFile(), change);
        AudioModule.cache.folders(new MusicFolders(musicFolders));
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
