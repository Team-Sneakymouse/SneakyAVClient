package com.sneakyav.client.model;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Models and their pictures on disk, each under its hash, so one is downloaded only the first time or when it changed.
 * Those used longest ago go when there are too many. On the file thread only.
 */
final class ModelStore {
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");
    /** All of LoM's together take a quarter of it. */
    private static final long MAX_BYTES = 640L << 20;
    private final Path folder;
    private final long most;
    /** About how many bytes are there; -1: not known yet. */
    private long all = -1;

    ModelStore(Path folder) {
        this(folder, MAX_BYTES);
    }

    ModelStore(Path folder, long most) {
        this.folder = folder;
        this.most = most;
    }

    /** Null if it isn't there. It may have been damaged since. */
    byte[] read(String hash) {
        if (all < 0) tidy();
        Path file = folder.resolve(hash);
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > ModelSource.MAX_BYTES) return null;
            byte[] bytes = Files.readAllBytes(file);
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
            return bytes;
        } catch (IOException e) {
            LOG.warn("Couldn't read a model", e);
            return null;
        }
    }

    void write(String hash, byte[] bytes) {
        if (all < 0 || all + bytes.length > most) tidy();
        if (all + bytes.length > most) return;
        try {
            Files.createDirectories(folder);
            Path part = Files.createTempFile(folder, "part", null);
            try {
                Files.write(part, bytes);
                Files.move(part, folder.resolve(hash), StandardCopyOption.REPLACE_EXISTING);
                all += bytes.length;
            } finally {
                Files.deleteIfExists(part);
            }
        } catch (IOException e) {
            LOG.warn("Couldn't keep a model", e); // it works without, until the next start
        }
    }

    private record Kept(Path file, long bytes, FileTime used) {
    }

    /** The first time, and whenever it is full. */
    private void tidy() {
        all = 0;
        if (!Files.isDirectory(folder)) return;
        List<Kept> kept = new ArrayList<>();
        try (Stream<Path> files = Files.list(folder)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                // the game stopped while it was written; a newer one may be another game's that uses this folder too
                if (name.startsWith("part") && Files.getLastModifiedTime(file).toMillis() < System.currentTimeMillis() - 3_600_000) Files.deleteIfExists(file);
                if (!name.matches("[0-9a-f]{64}")) continue;
                kept.add(new Kept(file, Files.size(file), Files.getLastModifiedTime(file)));
                all += kept.getLast().bytes;
            }
            if (all <= most * 7 / 8) return;
            kept.sort(Comparator.comparing(Kept::used));
            for (Kept old : kept) {
                if (all <= most * 3 / 4) return;
                Files.deleteIfExists(old.file);
                all -= old.bytes;
            }
        } catch (IOException e) {
            LOG.warn("Couldn't tidy up the models", e);
        }
    }
}
