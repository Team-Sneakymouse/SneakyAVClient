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
    private final MusicFolders folders;
    /** Songs found in the player's music folders, played from where they are. */
    private final Map<String, Path> found = new ConcurrentHashMap<>();
    private final Set<String> verified = ConcurrentHashMap.newKeySet();
    private final Map<String, String> extensions = new ConcurrentHashMap<>();
    private final Map<String, byte[][]> pending = new ConcurrentHashMap<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SneakySoundClient cache");
        t.setDaemon(true);
        return t;
    });

    /** Sends HAVE or WANT for a hash, on the connection the request came from (only if it's still the current one). */
    public interface Reply {
        void send(Object connection, int type, String hash);
    }

    private final Reply reply;

    public FileCache(Path dir, MusicFolders folders, Reply reply) {
        this.dir = dir;
        this.folders = folders;
        this.reply = reply;
    }

    /** OFFER on {@code connection}: answer HAVE if a verified copy is in the cache or the player's music folders, else WANT. */
    public void offer(String hash, long size, String ext, Object connection) {
        String safeHash = hash.toLowerCase();
        if (!safeHash.matches("[0-9a-f]{64}") || !ext.matches("[a-z0-9]{1,8}")) return;
        extensions.put(safeHash, ext);
        io.execute(() -> {
            reply.send(connection, have(safeHash, size, ext) ? SneakySoundClient.HAVE : SneakySoundClient.WANT, safeHash);
        });
    }

    private boolean have(String hash, long size, String ext) {
        if (verified.contains(hash)) return true;
        Path file = path(hash, ext);
        try {
            if (Files.isRegularFile(file) && Files.size(file) == size && MusicFolders.sha256(file).equals(hash)) {
                verified.add(hash);
                return true;
            }
        } catch (IOException ignored) {
        }
        Path own = folders.find(hash, size);
        if (own == null) return false;
        SneakySoundClient.LOGGER.info("Playing {} from your music folder instead of downloading it", own);
        found.put(hash, own);
        verified.add(hash);
        return true;
    }

    /**
     * CHUNK: collect, and once all are in, verify and write the file. A chunk count that differs from the download in
     * progress means a server that splits files differently is sending it again: start over with its chunks. Once the
     * file is stored, HAVE goes back on {@code connection}, the one the last chunk came on.
     */
    public void chunk(String hash, int index, int count, byte[] data, Object connection) {
        String safeHash = hash.toLowerCase();
        if (count <= 0 || count > 100_000 || index < 0 || index >= count) return;
        io.execute(() -> {
            if (verified.contains(safeHash)) return; // a repeat of a file already stored
            byte[][] parts = pending.compute(safeHash, (h, old) -> old != null && old.length == count ? old : new byte[count][]);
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
                reply.send(connection, SneakySoundClient.HAVE, safeHash);
            } catch (IOException e) {
                SneakySoundClient.LOGGER.warn("Could not write {}: {}", safeHash, e.toString());
            }
        });
    }

    /** Drops half-downloaded files: a server sends what it was sending again when asked again. */
    public void clearPartials() {
        io.execute(pending::clear);
    }

    /** The verified file, in the cache or a music folder, or null if it isn't here (yet). */
    public Path file(String hash) {
        if (!verified.contains(hash)) return null;
        Path own = found.get(hash);
        if (own != null) return own;
        String ext = extensions.get(hash);
        return ext != null ? path(hash, ext) : null;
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
