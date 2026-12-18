package com.sneakysoundclient;

import com.sneakysoundclient.voice.VoiceChat;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The sliders this player has heard something on. The Server sounds tab lists no other, so a sound someone else heard
 * first is no spoiler here. Only their ids are kept, in config/sneakysoundclient-heard-sliders.txt: the menu shows one
 * whenever the server has it, and nothing of one it no longer has. {@link #heard} and {@link #add} may be called from
 * any thread, the rest is the client thread's.
 */
final class HeardSliders {

    /** Voice chat's level for a slider nothing came in on for a moment. */
    private static final double SILENT_DB = -127;
    /** Simple Voice Chat's rule for a category's id: nothing else a server sends is kept. */
    private static final Pattern ID = Pattern.compile("[a-z_]{1,16}");
    /** More ids than any server has, so one can't fill the file. Once there are as many, every slider is listed. */
    static final int MOST = 1000;
    private static final long RETRY_NANOS = 10_000_000_000L;

    /** Made when first asked for: tests have no config folder. */
    private static final class Live {
        static final HeardSliders INSTANCE = new HeardSliders(
            FabricLoader.getInstance().getConfigDir().resolve("sneakysoundclient-heard-sliders.txt"));
    }

    private final Path file;
    private final Set<String> ids = ConcurrentHashMap.newKeySet();
    private volatile boolean changed;
    private long retryAt;
    private boolean failed;

    HeardSliders(Path file) {
        this.file = file;
        try {
            if (Files.exists(file)) Files.readAllLines(file).stream().map(String::trim).filter(id -> ID.matcher(id).matches()).limit(MOST).forEach(ids::add);
        } catch (IOException e) {
            SneakySoundClient.LOGGER.warn("Couldn't read {}: {}", file, e.toString());
        }
    }

    static HeardSliders live() {
        return Live.INSTANCE;
    }

    boolean heard(String slider) {
        return ids.contains(slider) || ids.size() >= MOST;
    }

    void add(String slider) {
        if (ids.size() < MOST && ID.matcher(slider).matches() && ids.add(slider)) changed = true;
    }

    /** Every client tick in a world: what voice chat is playing. What this mod plays itself comes through {@link #add}. */
    void tick(VoiceChat voice, long now) {
        if (voice.categoryLevels()) {
            for (String slider : voice.categories()) {
                if (!heard(slider) && voice.categoryLevel(slider) > SILENT_DB) add(slider);
            }
        }
        if (changed && (!failed || now - retryAt >= 0)) save(now);
    }

    /** Those of {@code sounds} to list: all of them with a voice chat that can't say what it plays. */
    List<MixerModel.Sound> among(List<MixerModel.Sound> sounds, VoiceChat voice) {
        if (!voice.categoryLevels()) return sounds;
        // "Everything else" isn't a slider of the server's
        List<String> servers = voice.categories();
        return sounds.stream().filter(sound -> heard(sound.id()) || !servers.contains(sound.id())).toList();
    }

    private void save(long now) {
        changed = false;
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.write(temp, new TreeSet<>(ids));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            failed = false;
        } catch (IOException e) {
            SneakySoundClient.LOGGER.warn("Couldn't write {}: {}", file, e.toString());
            changed = true;
            failed = true;
            retryAt = now + RETRY_NANOS;
        }
    }
}
