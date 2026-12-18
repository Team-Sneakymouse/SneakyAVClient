package com.sneakysoundclient;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The sliders this player has heard something on. The Server sounds tab lists no other, so a sound someone else heard
 * first is no spoiler here. Only their ids are kept, in config/sneakysoundclient-heard-sliders.txt: the menu shows one
 * whenever the server has it, and nothing of one it no longer has. Voice chat says what it plays
 * by its event, this mod's own voices by theirs. {@link #heard} and {@link #add} may be called from any thread, the rest
 * is the client thread's.
 */
final class HeardSliders {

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
    /** False when the file is there and couldn't be read: writing would lose what it holds. */
    private boolean readable = true;

    HeardSliders(Path file) {
        this.file = file;
        try {
            Files.readAllLines(file, StandardCharsets.ISO_8859_1).stream().map(String::trim).filter(id -> ID.matcher(id).matches()).limit(MOST).forEach(ids::add);
        } catch (NoSuchFileException e) {
            // nothing heard yet
        } catch (IOException e) {
            SneakySoundClient.LOGGER.warn("Couldn't read {}, so it stays as it is: {}", file, e.toString());
            readable = false;
        }
    }

    static HeardSliders live() {
        return Live.INSTANCE;
    }

    boolean heard(String slider) {
        return ids.contains(slider) || ids.size() >= MOST;
    }

    /** Sound on this slider reached the player. Called for every bit of it. */
    void add(String slider) {
        if (!heard(slider) && ids.size() < MOST && ID.matcher(slider).matches() && ids.add(slider)) changed = true;
    }

    /** Every client tick, and with {@code now} null when there may be no other: writes what is new. */
    void save(Long now) {
        if (changed && readable && (now == null || !failed || now - retryAt >= 0)) write(now == null ? 0 : now);
    }

    /** Those of {@code sounds} to list: the ones heard, and "Everything else", which isn't one of the server's {@code sliders}. */
    List<MixerModel.Sound> among(List<MixerModel.Sound> sounds, Collection<String> sliders) {
        return sounds.stream().filter(sound -> heard(sound.id()) || !sliders.contains(sound.id())).toList();
    }

    private void write(long now) {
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
