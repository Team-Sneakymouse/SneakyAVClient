package com.sneakysoundclient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** <gameDir>/sneakysendsound-cache/<hash>.<ext>, with OFFER/CHUNK handling. All disk work runs on one IO thread. */
public final class FileCache {

    private final Path dir;
    private final Set<String> verified = ConcurrentHashMap.newKeySet();
    private final Map<String, String> extensions = new ConcurrentHashMap<>();
    private final Map<String, byte[][]> pending = new ConcurrentHashMap<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SneakySoundClient cache");
        t.setDaemon(true);
        return t;
    });

    public FileCache(Path dir) {
        this.dir = dir;
    }

    /** OFFER: answer HAVE if a verified copy exists, else WANT. */
    public void offer(String hash, long size, String ext) {
        String safeHash = hash.toLowerCase();
        if (!safeHash.matches("[0-9a-f]{64}") || !ext.matches("[a-z0-9]{1,8}")) return;
        extensions.put(safeHash, ext);
        io.execute(() -> {
            Path file = path(safeHash, ext);
            boolean have = verified.contains(safeHash);
            if (!have && Files.isRegularFile(file)) {
                try {
                    have = Files.size(file) == size && sha256(Files.readAllBytes(file)).equals(safeHash);
                } catch (IOException e) {
                    have = false;
                }
                if (have) verified.add(safeHash);
            }
            SneakySoundClient.sendHash(have ? SneakySoundClient.HAVE : SneakySoundClient.WANT, safeHash);
        });
    }

    /** CHUNK: collect, and once all are in, verify and write the file. */
    public void chunk(String hash, int index, int count, byte[] data) {
        String safeHash = hash.toLowerCase();
        if (count <= 0 || count > 100_000 || index < 0 || index >= count) return;
        io.execute(() -> {
            byte[][] parts = pending.computeIfAbsent(safeHash, h -> new byte[count][]);
            if (parts.length != count) return;
            parts[index] = data;
            for (byte[] part : parts) if (part == null) return;
            pending.remove(safeHash);

            int total = 0;
            for (byte[] part : parts) total += part.length;
            byte[] all = new byte[total];
            int pos = 0;
            for (byte[] part : parts) {
                System.arraycopy(part, 0, all, pos, part.length);
                pos += part.length;
            }
            if (!sha256(all).equals(safeHash)) {
                SneakySoundClient.LOGGER.warn("Downloaded file {} failed its hash check", safeHash);
                return;
            }
            String ext = extensions.getOrDefault(safeHash, "ogg");
            try {
                Files.createDirectories(dir);
                Path tmp = dir.resolve(safeHash + ".tmp");
                Files.write(tmp, all);
                Files.move(tmp, path(safeHash, ext), StandardCopyOption.REPLACE_EXISTING);
                verified.add(safeHash);
            } catch (IOException e) {
                SneakySoundClient.LOGGER.warn("Could not write {}: {}", safeHash, e.toString());
            }
        });
    }

    /** The verified cached file, or null if it isn't here (yet). */
    public Path file(String hash) {
        String ext = extensions.get(hash);
        return ext != null && verified.contains(hash) ? path(hash, ext) : null;
    }

    private Path path(String hash, String ext) {
        return dir.resolve(hash + "." + ext);
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
