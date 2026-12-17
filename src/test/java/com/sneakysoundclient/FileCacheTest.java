package com.sneakysoundclient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileCacheTest {

    private static final byte[] FILE = new byte[3000];

    static {
        for (int i = 0; i < FILE.length; i++) FILE[i] = (byte) (i * 7);
    }

    private static final String HASH = FileCache.sha256(FILE);

    private static void send(FileCache cache, int size) {
        int count = (FILE.length + size - 1) / size;
        for (int i = 0; i < count; i++) cache.chunk(HASH, i, count, Arrays.copyOfRange(FILE, i * size, Math.min(FILE.length, (i + 1) * size)));
    }

    private final List<String> stored = new java.util.concurrent.CopyOnWriteArrayList<>();

    private static boolean written(Path dir) throws InterruptedException {
        Path file = dir.resolve(HASH + ".ogg");
        for (int i = 0; i < 200 && !Files.exists(file); i++) Thread.sleep(10);
        return Files.exists(file);
    }

    @Test
    void aDownloadStartsOverWhenTheChunkCountChanges(@TempDir Path dir) throws Exception {
        FileCache cache = new FileCache(dir, new MusicFolders(List.of()), stored::add);
        // half of it from a server with 1000-byte chunks, then the whole file again from one with 1500-byte chunks
        cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000));
        send(cache, 1500);
        assertTrue(written(dir));
        assertArrayEquals(FILE, Files.readAllBytes(dir.resolve(HASH + ".ogg")));
        for (int i = 0; i < 100 && stored.isEmpty(); i++) Thread.sleep(10);
        assertEquals(List.of(HASH), stored, "told once it's stored, so HAVE goes to the server");
    }

    @Test
    void halfDownloadsAreDroppedOnDisconnect(@TempDir Path dir) throws Exception {
        FileCache cache = new FileCache(dir, new MusicFolders(List.of()), stored::add);
        cache.chunk(HASH, 0, 2, Arrays.copyOfRange(FILE, 0, 1500));
        cache.clearPartials();
        cache.chunk(HASH, 1, 2, Arrays.copyOfRange(FILE, 1500, 3000));
        assertFalse(written(dir), "the first half went with the disconnect");
        send(cache, 1500);
        assertTrue(written(dir));
    }
}
