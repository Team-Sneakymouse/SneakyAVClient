package com.sneakysoundclient;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The player's own music folders, searched before downloading a song: a file there with exactly the server's bytes
 * (same size, same SHA-256) is played from where it is, so the server never sends it. Only files of the offered size are
 * ever read, so a big library costs one folder walk, not hashing everything. Never writes to these folders.
 */
public final class MusicFolders {

    static final long RESCAN_NANOS = 60_000_000_000L;
    private static final int MAX_DEPTH = 12;

    private final List<Path> folders;
    private final LongSupplier clock;
    private Map<Long, List<Path>> bySize = Map.of();
    private long scannedAt;
    private boolean scanned;

    public MusicFolders(List<Path> folders) {
        this(folders, System::nanoTime);
    }

    MusicFolders(List<Path> folders, LongSupplier clock) {
        this.folders = List.copyOf(folders);
        this.clock = clock;
    }

    public boolean isEmpty() {
        return folders.isEmpty();
    }

    /** Whether a file is in one of the folders. */
    boolean covers(Path file) {
        return folders.stream().anyMatch(file::startsWith);
    }

    /** As {@link #covers}, by where both really are: a folder may be listed by another name or through a link. */
    boolean reaches(Path file) {
        Path real = real(file);
        return folders.stream().anyMatch(folder -> real.startsWith(real(folder)));
    }

    private static Path real(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /**
     * A file in the folders with these exact bytes, or null. Walks the folders again if a minute has passed since the
     * last walk, so songs added while playing are found. Call from one thread (the cache's).
     */
    public Path find(String hash, long size) {
        if (folders.isEmpty()) return null;
        Path found = match(hash, size);
        if (found == null && (!scanned || clock.getAsLong() - scannedAt > RESCAN_NANOS)) {
            scan();
            found = match(hash, size);
        }
        return found;
    }

    private Path match(String hash, long size) {
        if (!scanned) return null;
        for (Path candidate : bySize.getOrDefault(size, List.of())) {
            try {
                if (Files.size(candidate) == size && sha256(candidate).equals(hash)) return candidate;
            } catch (IOException ignored) {
                // Moved or unreadable since the walk: not a match.
            }
        }
        return null;
    }

    private void scan() {
        Map<Long, List<Path>> index = new HashMap<>();
        int files = 0;
        for (Path folder : folders) {
            if (!Files.isDirectory(folder)) {
                SneakySoundClient.LOGGER.warn("Music folder {} isn't a folder: skipped", folder);
                continue;
            }
            try (Stream<Path> walk = Files.walk(folder, MAX_DEPTH)) {
                for (Path file : (Iterable<Path>) walk::iterator) {
                    if (!isAudio(file) || !Files.isRegularFile(file)) continue;
                    try {
                        index.computeIfAbsent(Files.size(file), s -> new ArrayList<>()).add(file);
                        files++;
                    } catch (IOException ignored) {
                    }
                }
            } catch (IOException | java.io.UncheckedIOException e) {
                SneakySoundClient.LOGGER.warn("Couldn't read music folder {}: {}", folder, e.toString());
            }
        }
        bySize = index;
        scanned = true;
        scannedAt = clock.getAsLong();
        SneakySoundClient.LOGGER.info("Music folders: {} audio files in {} folders", files, folders.size());
    }

    static boolean isAudio(Path file) {
        if (file.getFileName() == null) return false; // a drive's root, listed as a folder
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".ogg") || name.endsWith(".oga") || name.endsWith(".wav");
    }

    /** SHA-256 of a file, streamed rather than read whole. */
    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A path cut at the start until it {@code fits}, so the folder's own name shows: whole names while that works, else
     * as much of the end as there is room for.
     */
    static String shortened(String path, String separator, Predicate<String> fits) {
        if (fits.test(path)) return path;
        for (int at = path.indexOf(separator, 1); at >= 0; at = path.indexOf(separator, at + 1)) {
            String cut = "..." + path.substring(at);
            if (fits.test(cut)) return cut;
        }
        int from = 0;
        while (from < path.length() && !fits.test("..." + path.substring(from))) from = path.offsetByCodePoints(from, 1);
        return "..." + path.substring(from);
    }

    /** The list file's lines with {@code folder} added, unless it's listed; everything else stays. */
    static List<String> with(List<String> lines, Path folder) {
        if (parse(lines).contains(folder)) return lines;
        List<String> next = new ArrayList<>(lines);
        next.add(folder.toString());
        return next;
    }

    /** The list file's lines without those naming {@code folder}; comments stay. */
    static List<String> without(List<String> lines, Path folder) {
        return lines.stream().filter(line -> !parse(List.of(line)).contains(folder)).toList();
    }

    /** Folders from a list file: one per line, # starts a comment, blank lines skipped. */
    static List<Path> parse(List<String> lines) {
        List<Path> folders = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            if (trimmed.length() > 1 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) trimmed = trimmed.substring(1, trimmed.length() - 1);
            try {
                folders.add(Path.of(trimmed));
            } catch (java.nio.file.InvalidPathException e) {
                SneakySoundClient.LOGGER.warn("Music folder '{}' isn't a possible path: skipped", trimmed);
            }
        }
        return folders;
    }
}
