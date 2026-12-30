package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileCacheTest {

    private static final byte[] FILE = new byte[3000];

    static {
        for (int i = 0; i < FILE.length; i++) FILE[i] = (byte) (i * 7);
    }

    private static final String HASH = sha256(FILE);
    private static final Object CONNECTION = "first";

    /** What the cache sent back: "HAVE hash@connection" or "WANT ...". */
    private final List<String> replies = new CopyOnWriteArrayList<>();

    private FileCache cache(Path dir) {
        return cache(dir, FileCache.DEFAULT_MAX_CACHE_BYTES);
    }

    private FileCache cache(Path dir, long quota) {
        return cache(dir, quota, FileCache.IDLE_NANOS);
    }

    /** Every cache a test made, closed after it. */
    private final List<FileCache> opened = new CopyOnWriteArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void closeCaches() {
        opened.forEach(FileCache::close);
    }

    private FileCache cache(Path dir, long quota, long idle) {
        return open(new FileCache(dir, new MusicFolders(List.of()), (connection, type, hash) ->
                replies.add((type == AudioModule.HAVE ? "HAVE " : "WANT ") + hash + "@" + connection), quota, idle));
    }

    private FileCache open(FileCache cache) {
        opened.add(cache);
        return cache;
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void send(FileCache cache, byte[] file, String hash, int size, Object connection) {
        int count = Math.max(1, (file.length + size - 1) / size);
        for (int i = 0; i < count; i++) cache.chunk(hash, i, count, Arrays.copyOfRange(file, i * size, Math.min(file.length, (i + 1) * size)), connection);
    }

    /** OFFER, and the WANT it should get. */
    private void ask(FileCache cache, byte[] file, String hash, Object connection) throws Exception {
        cache.offer(hash, file.length, "ogg", connection);
        cache.awaitIdle();
        assertEquals("WANT " + hash + "@" + connection, replies.getLast());
    }

    @Test
    void aFileAskedForIsStoredAndAnsweredOnceOnItsConnection(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION); // a repeat once stored
        cache.awaitIdle();
        assertArrayEquals(FILE, Files.readAllBytes(dir.resolve(HASH + ".ogg")));
        assertEquals(List.of("WANT " + HASH + "@first", "HAVE " + HASH + "@first"), replies);
        assertEquals(dir.resolve(HASH + ".ogg"), cache.file(HASH));
    }

    @Test
    void chunksNobodyAskedForAreIgnored(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        send(cache, FILE, HASH, 1000, CONNECTION); // no OFFER
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, "another connection");
        cache.awaitIdle();
        assertFalse(Files.exists(dir.resolve(HASH + ".ogg")));
        assertEquals(1, replies.size(), "only the WANT");
    }

    @Test
    void aDownloadStartsOverWhenTheChunkCountChanges(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        ask(cache, FILE, HASH, CONNECTION);
        cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION); // a server splitting it in three
        send(cache, FILE, HASH, 1500, CONNECTION); // another, in two
        cache.awaitIdle();
        assertArrayEquals(FILE, Files.readAllBytes(dir.resolve(HASH + ".ogg")));
        assertEquals("HAVE " + HASH + "@first", replies.getLast());
    }

    @Test
    void aDisconnectDropsDownloadsSoNothingGoesToTheNextServer(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        ask(cache, FILE, HASH, CONNECTION);
        cache.chunk(HASH, 0, 2, Arrays.copyOfRange(FILE, 0, 1500), CONNECTION);
        cache.clearPartials();
        cache.chunk(HASH, 1, 2, Arrays.copyOfRange(FILE, 1500, 3000), CONNECTION);
        cache.awaitIdle();
        assertFalse(Files.exists(dir.resolve(HASH + ".ogg")));
        assertEquals(1, replies.size());
        try (var files = Files.list(dir)) {
            assertEquals(0, files.count(), "no half-written file left");
        }
    }

    @Test
    void moreBytesThanOfferedOrAGapEndTheDownload(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        byte[] small = Arrays.copyOf(FILE, 2000);
        cache.offer(HASH, small.length, "ogg", CONNECTION); // says 2000 bytes, sends 3000
        cache.awaitIdle();
        send(cache, FILE, HASH, 1000, CONNECTION);
        cache.awaitIdle();
        assertFalse(Files.exists(dir.resolve(HASH + ".ogg")));

        ask(cache, FILE, HASH, CONNECTION);
        cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION);
        cache.chunk(HASH, 2, 3, Arrays.copyOfRange(FILE, 2000, 3000), CONNECTION); // chunk 1 never came
        cache.chunk(HASH, 1, 3, Arrays.copyOfRange(FILE, 1000, 2000), CONNECTION);
        cache.awaitIdle();
        assertFalse(Files.exists(dir.resolve(HASH + ".ogg")));
        assertTrue(replies.stream().noneMatch(r -> r.startsWith("HAVE")));
    }

    @Test
    void aDeletedFileIsAskedForAgain(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION);
        cache.awaitIdle();
        Files.delete(dir.resolve(HASH + ".ogg"));
        assertEquals(null, cache.file(HASH), "not for playback either");
        ask(cache, FILE, HASH, CONNECTION);
    }

    @Test
    void overTheQuotaTheFileUsedLongestAgoGoes(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir, 5000);
        byte[] second = Arrays.copyOf(FILE, 2500);
        second[0] = 1;
        String secondHash = sha256(second);
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION);
        cache.awaitIdle();
        Files.setLastModifiedTime(dir.resolve(HASH + ".ogg"), FileTime.fromMillis(1000));
        cache = cache(dir, 5000); // a new session: the first file's HAVE no longer pins it
        cache.awaitIdle();
        ask(cache, second, secondHash, CONNECTION);
        send(cache, second, secondHash, 1000, CONNECTION);
        cache.awaitIdle();
        assertFalse(Files.exists(dir.resolve(HASH + ".ogg")), "3000 + 2500 is over 5000");
        assertTrue(Files.exists(dir.resolve(secondHash + ".ogg")));
        assertEquals(null, cache.file(HASH));
    }

    @Test
    void halfWrittenFilesFromLastTimeAreRemoved(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve(HASH + ".part"), new byte[10]);
        Files.write(dir.resolve(HASH + ".tmp"), new byte[10]); // an older version's
        cache(dir).awaitIdle();
        try (var files = Files.list(dir)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void onlyOggAndWavAreTaken(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        cache.offer(HASH, FILE.length, "part", CONNECTION);
        cache.awaitIdle();
        assertTrue(replies.isEmpty());
    }

    @Test
    void filesPromisedOrNotOursAreNeverEvictedAndDownloadsCountAtTheirSize(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir, 5000);
        Files.write(dir.resolve("notes.ogg"), new byte[10_000]); // the player's, not a hash name
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION);
        cache.awaitIdle();
        Files.setLastModifiedTime(dir.resolve(HASH + ".ogg"), FileTime.fromMillis(1000));
        byte[] second = Arrays.copyOf(FILE, 2500);
        second[0] = 1;
        String secondHash = sha256(second);
        cache.offer(secondHash, second.length, "ogg", CONNECTION); // 3000 + 2500: over 5000, but the first was promised
        cache.awaitIdle();
        assertTrue(Files.exists(dir.resolve(HASH + ".ogg")), "pinned by its HAVE");
        assertTrue(Files.exists(dir.resolve("notes.ogg")), "not ours");
    }

    @Test
    void foreignFilesSurviveTheStartupCleanAndTempFilesAreNotFollowed(@TempDir Path dir) throws Exception {
        Path elsewhere = Files.createTempFile("target", ".txt");
        try {
            Files.write(dir.resolve("mine.part"), new byte[1]);
            Files.createSymbolicLink(dir.resolve(HASH + ".part"), elsewhere);
            FileCache cache = cache(dir);
            cache.awaitIdle();
            assertTrue(Files.exists(dir.resolve("mine.part")), "not a name we make");
            assertTrue(Files.exists(elsewhere), "the link went, not what it points to");
            ask(cache, FILE, HASH, CONNECTION);
            send(cache, FILE, HASH, 1000, CONNECTION);
            cache.awaitIdle();
            assertArrayEquals(FILE, Files.readAllBytes(dir.resolve(HASH + ".ogg")));
            assertEquals(0, Files.size(elsewhere));
        } finally {
            Files.deleteIfExists(elsewhere);
        }
    }

    @Test
    void aCacheFolderThatIsALinkIsNotWrittenTo(@TempDir Path dir) throws Exception {
        Path real = Files.createDirectory(dir.resolve("real"));
        Path link = Files.createSymbolicLink(dir.resolve("cache"), real);
        FileCache cache = cache(link);
        cache.offer(HASH, FILE.length, "ogg", CONNECTION);
        cache.awaitIdle();
        assertTrue(replies.isEmpty(), "no WANT");
    }

    @Test
    void aDownloadThatStopsGettingChunksGivesUpItsSlot(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir, FileCache.DEFAULT_MAX_CACHE_BYTES, 50_000_000L);
        for (int i = 0; i < FileCache.MAX_DOWNLOADS; i++) {
            byte[] other = Arrays.copyOf(FILE, 100 + i);
            ask(cache, other, sha256(other), CONNECTION);
        }
        Thread.sleep(100); // all of them stopped getting chunks
        ask(cache, FILE, HASH, CONNECTION);
        String[] gone = new String[FileCache.MAX_DOWNLOADS];
        for (int i = 0; i < gone.length; i++) gone[i] = sha256(Arrays.copyOf(FILE, 100 + i));
        for (String hash : gone) {
            cache.chunk(hash, 0, 1, Arrays.copyOf(FILE, 100), CONNECTION); // too late: expired, not taken
        }
        cache.awaitIdle();
        for (String hash : gone) assertEquals(null, cache.file(hash));
    }


    @Test
    void pinnedFilesOverTheQuotaStopNewDownloads(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir, 5000);
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION); // 3000, pinned by its HAVE
        cache.awaitIdle();
        byte[] second = Arrays.copyOf(FILE, 2500);
        second[0] = 1;
        cache.offer(sha256(second), second.length, "ogg", CONNECTION);
        cache.awaitIdle();
        assertEquals(2, replies.size(), "no WANT: 3000 pinned + 2500 is over 5000");
        assertTrue(Files.exists(dir.resolve(HASH + ".ogg")));
    }

    @Test
    void aFileHeldByAPlayIsNeverEvictedUntilReleased(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir, 5000);
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION);
        cache.awaitIdle();
        assertEquals(dir.resolve(HASH + ".ogg"), cache.hold(HASH));
        forgetPins(cache); // the HAVE pin ran out: only the hold keeps it
        byte[] second = Arrays.copyOf(FILE, 2500);
        second[0] = 1;
        String secondHash = sha256(second);
        cache.offer(secondHash, second.length, "ogg", CONNECTION);
        cache.awaitIdle();
        assertTrue(Files.exists(dir.resolve(HASH + ".ogg")), "held: kept over the quota");
        assertEquals(2, replies.size(), "so no room, no WANT");
        cache.release(HASH);
        ask(cache, second, secondHash, CONNECTION);
        assertFalse(Files.exists(dir.resolve(HASH + ".ogg")), "released: it can go");
        assertEquals(null, cache.hold(HASH));
    }

    @Test
    void aDownloadFinishedAfterADisconnectIsNotKept(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION);
        cache.clearPartials(); // before the IO thread may have stored it
        cache.awaitIdle();
        if (cache.file(HASH) == null) {
            assertFalse(Files.exists(dir.resolve(HASH + ".ogg")));
            assertTrue(replies.stream().noneMatch(r -> r.startsWith("HAVE")));
        } else {
            assertTrue(replies.contains("HAVE " + HASH + "@first"), "stored before the disconnect: then it's whole and told");
        }
    }

    @Test
    void anAbandonedDownloadExpiresOnItsOwnAndRepeatsDontKeepItAlive(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir, FileCache.DEFAULT_MAX_CACHE_BYTES, 200_000_000L);
        ask(cache, FILE, HASH, CONNECTION);
        cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION);
        for (int i = 0; i < 10; i++) { // a repeat of chunk 0 is no progress
            Thread.sleep(50);
            cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION);
        }
        Thread.sleep(250); // no OFFER meanwhile: the timer expires it
        cache.chunk(HASH, 1, 3, Arrays.copyOfRange(FILE, 1000, 2000), CONNECTION);
        cache.chunk(HASH, 2, 3, Arrays.copyOfRange(FILE, 2000, 3000), CONNECTION);
        cache.awaitIdle();
        assertEquals(null, cache.file(HASH));
        assertTrue(replies.stream().noneMatch(r -> r.startsWith("HAVE")));
    }

    @Test
    void aReOfferStartsTheDownloadOverSoASlowResendKeepsItAlive(@TempDir Path dir) throws Exception {
        long idle = 300_000_000L;
        FileCache cache = cache(dir, FileCache.DEFAULT_MAX_CACHE_BYTES, idle);
        ask(cache, FILE, HASH, CONNECTION);
        for (int i = 0; i < 4; i++) cache.chunk(HASH, i, 6, Arrays.copyOfRange(FILE, i * 500, (i + 1) * 500), CONNECTION);
        cache.awaitIdle();
        ask(cache, FILE, HASH, CONNECTION); // the server starts over
        // resent slowly: each chunk inside the idle time, all of them well past it
        for (int i = 0; i < 6; i++) {
            Thread.sleep(150);
            cache.chunk(HASH, i, 6, Arrays.copyOfRange(FILE, i * 500, (i + 1) * 500), CONNECTION);
        }
        cache.awaitIdle();
        assertArrayEquals(FILE, Files.readAllBytes(cache.file(HASH)));
        assertEquals("HAVE " + HASH + "@" + CONNECTION, replies.getLast());
    }

    @Test
    void aDisconnectWhileTheFilesAreHashedAsksForNothingAndEvictsNothing(@TempDir Path dir) throws Exception {
        byte[] other = Arrays.copyOf(FILE, FILE.length);
        other[0]++;
        Path kept = dir.resolve(sha256(other) + ".ogg");
        Files.createDirectories(dir);
        Files.write(kept, other); // in the cache, not pinned: room for the download would evict it
        java.util.concurrent.CountDownLatch hashing = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch disconnected = new java.util.concurrent.CountDownLatch(1);
        // the music folder walk stands in for slow hashing: it holds until the disconnect
        MusicFolders folders = new MusicFolders(List.of(Files.createDirectories(dir.resolveSibling(dir.getFileName() + "-music"))), () -> {
            hashing.countDown();
            try {
                disconnected.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return System.nanoTime();
        });
        FileCache cache = open(new FileCache(dir, folders, (connection, type, hash) ->
                replies.add((type == AudioModule.HAVE ? "HAVE " : "WANT ") + hash + "@" + connection), 4000, FileCache.IDLE_NANOS));
        cache.offer(HASH, FILE.length, "ogg", CONNECTION);
        assertTrue(hashing.await(5, java.util.concurrent.TimeUnit.SECONDS));
        cache.clearPartials();
        disconnected.countDown();
        cache.awaitIdle();
        assertEquals(List.of(), replies, "no WANT for the old connection");
        assertTrue(Files.exists(kept), "nothing evicted for it");
        send(cache, FILE, HASH, 1000, CONNECTION);
        cache.awaitIdle();
        assertEquals(null, cache.file(HASH), "no download to take chunks");
    }

    @Test
    void withEverySlotTakenANewOfferReplacesTheDownloadIdleLongest(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        byte[][] files = new byte[FileCache.MAX_DOWNLOADS + 1][];
        String[] hashes = new String[files.length];
        for (int i = 0; i < files.length; i++) {
            files[i] = Arrays.copyOf(FILE, FILE.length);
            files[i][0] = (byte) i;
            hashes[i] = sha256(files[i]);
        }
        for (int i = 0; i < FileCache.MAX_DOWNLOADS; i++) {
            ask(cache, files[i], hashes[i], CONNECTION);
            Thread.sleep(5);
        }
        // all abandoned part way but download 0, which got a chunk last
        for (int i = 1; i < FileCache.MAX_DOWNLOADS; i++) cache.chunk(hashes[i], 0, 3, Arrays.copyOfRange(files[i], 0, 1000), CONNECTION);
        cache.awaitIdle();
        Thread.sleep(5);
        cache.chunk(hashes[0], 0, 3, Arrays.copyOfRange(files[0], 0, 1000), CONNECTION);
        cache.awaitIdle();
        ask(cache, files[FileCache.MAX_DOWNLOADS], hashes[FileCache.MAX_DOWNLOADS], CONNECTION); // asked for, not ignored
        send(cache, files[FileCache.MAX_DOWNLOADS], hashes[FileCache.MAX_DOWNLOADS], 1000, CONNECTION);
        // download 1 went quiet first: its slot went, the rest go on
        for (int i = 0; i < FileCache.MAX_DOWNLOADS; i++) {
            for (int c = 1; c < 3; c++) cache.chunk(hashes[i], c, 3, Arrays.copyOfRange(files[i], c * 1000, (c + 1) * 1000), CONNECTION);
        }
        cache.awaitIdle();
        assertEquals(null, cache.file(hashes[1]), "the one idle longest was dropped");
        for (int i : new int[] {0, 2, 3, FileCache.MAX_DOWNLOADS}) assertArrayEquals(files[i], Files.readAllBytes(cache.file(hashes[i])), "download " + i);
    }

    @Test
    void aDisconnectWhileEvictingFreesTheRoomSoNothingGoes(@TempDir Path dir) throws Exception {
        byte[] other = Arrays.copyOf(FILE, FILE.length);
        other[0]++;
        Path kept = dir.resolve(sha256(other) + ".ogg");
        Files.createDirectories(dir);
        Files.write(kept, other); // in the cache, not pinned
        FileCache cache = cache(dir, 5000);
        // a new download needs room: eviction looks, and then the player disconnects
        cache.beforeEvicting = cache::clearPartials;
        cache.offer(HASH, FILE.length, "ogg", CONNECTION);
        cache.awaitIdle();
        assertTrue(Files.exists(kept), "the download that needed the room is gone: nothing evicted for it");
    }

    @Test
    void everyFileCountsAtLeastItsMinimumSoTinyFilesCantPileUp(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir);
        for (int i = 0; i < 5; i++) { // five tiny files from before, oldest first
            byte[] tiny = new byte[100];
            tiny[0] = (byte) i;
            Path f = Files.write(dir.resolve(sha256(tiny) + ".ogg"), tiny);
            Files.setLastModifiedTime(f, FileTime.fromMillis(1000L * (i + 1)));
        }
        FileCache cache = open(new FileCache(dir, new MusicFolders(List.of()), (c, t, h) -> replies.add(h), 4000, FileCache.IDLE_NANOS, 1000));
        cache.offer(HASH, FILE.length, "ogg", CONNECTION); // 3000 bytes, and five at 1000 each: 8000 over 4000
        cache.awaitIdle();
        long left;
        try (var files = Files.list(dir)) {
            left = files.filter(f -> f.getFileName().toString().matches("[0-9a-f]{64}\\.ogg")).count();
        }
        assertEquals(1, left, "100 bytes each, but 1000 each against the quota: room for one beside the 3000");
    }

    @Test
    void underTheQuotaTheFolderIsntLookedThroughAgainAndExpiredPinsGoWhenItIs(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        for (int i = 0; i < 10; i++) cache.pin("ab".repeat(31) + String.format("%02d", i), 1);
        Thread.sleep(5);
        ask(cache, FILE, HASH, CONNECTION);
        cache.awaitIdle();
        assertEquals(1, cache.scans, "the first look");
        assertEquals(0, cache.pinnedCount(), "expired pins went with it");
        send(cache, FILE, HASH, 1000, CONNECTION);
        byte[] second = Arrays.copyOf(FILE, 2500);
        second[0] = 1;
        ask(cache, second, sha256(second), CONNECTION);
        send(cache, second, sha256(second), 1000, CONNECTION);
        cache.awaitIdle();
        assertEquals(1, cache.scans, "known to be far under the quota: no look, no sort");
    }

    @Test
    void aCacheFolderThatCantBeListedTakesNoNewDownloads(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        cache.awaitIdle();
        cache.lister = folder -> {
            throw new java.nio.file.AccessDeniedException(folder.toString());
        };
        cache.offer(HASH, FILE.length, "ogg", CONNECTION);
        cache.awaitIdle();
        assertTrue(replies.isEmpty(), "what's stored is unknown: no WANT " + replies);
        cache.lister = Files::newDirectoryStream;
        ask(cache, FILE, HASH, CONNECTION); // once a look works, it's asked for
    }

    @Test
    void aLateChunkFromBeforeAReOfferIsSkippedUntilTheNewChunkZero(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        ask(cache, FILE, HASH, CONNECTION);
        cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION);
        cache.chunk(HASH, 1, 3, Arrays.copyOfRange(FILE, 1000, 2000), CONNECTION);
        ask(cache, FILE, HASH, CONNECTION); // OFFERed again: it starts from empty
        cache.chunk(HASH, 2, 3, Arrays.copyOfRange(FILE, 2000, 3000), CONNECTION); // the old transfer's last, late
        send(cache, FILE, HASH, 1000, CONNECTION); // the new transfer, from 0
        cache.awaitIdle();
        assertArrayEquals(FILE, Files.readAllBytes(dir.resolve(HASH + ".ogg")));
        assertEquals(List.of("WANT " + HASH + "@first", "WANT " + HASH + "@first", "HAVE " + HASH + "@first"), replies);
    }

    @Test
    void closingDeletesPartialDownloadsEvenWithItsThreadStuck(@TempDir Path dir) throws Exception {
        byte[] other = FILE.clone();
        other[0] = 1;
        String otherHash = sha256(other);
        java.util.concurrent.CountDownLatch stuck = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        FileCache cache = open(new FileCache(dir, new MusicFolders(List.of()), (connection, type, hash) -> {
            replies.add((type == AudioModule.HAVE ? "HAVE " : "WANT ") + hash + "@" + connection);
            if (hash.equals(otherHash)) { // the IO thread hangs answering it
                stuck.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, FileCache.DEFAULT_MAX_CACHE_BYTES, FileCache.IDLE_NANOS));
        try {
            ask(cache, FILE, HASH, CONNECTION);
            cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION);
            cache.awaitIdle();
            assertTrue(Files.exists(dir.resolve(HASH + ".part")));
            cache.offer(otherHash, other.length, "ogg", CONNECTION);
            assertTrue(stuck.await(2, java.util.concurrent.TimeUnit.SECONDS));
            cache.chunk(HASH, 1, 3, Arrays.copyOfRange(FILE, 1000, 2000), CONNECTION); // queued behind it
            long started = System.nanoTime();
            cache.close();
            assertTrue(System.nanoTime() - started < 500_000_000L, "doesn't wait for the stuck thread");
            assertFalse(Files.exists(dir.resolve(HASH + ".part")), "the half-written file is gone");
        } finally {
            release.countDown();
        }
    }

    @Test
    void aDisconnectThenCloseLeavesNoPartialEvenWithTheThreadStuck(@TempDir Path dir) throws Exception {
        byte[] other = FILE.clone();
        other[0] = 1;
        String otherHash = sha256(other);
        java.util.concurrent.CountDownLatch stuck = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        FileCache cache = open(new FileCache(dir, new MusicFolders(List.of()), (connection, type, hash) -> {
            replies.add((type == AudioModule.HAVE ? "HAVE " : "WANT ") + hash + "@" + connection);
            if (hash.equals(otherHash)) {
                stuck.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, FileCache.DEFAULT_MAX_CACHE_BYTES, FileCache.IDLE_NANOS));
        try {
            ask(cache, FILE, HASH, CONNECTION);
            cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION);
            cache.awaitIdle();
            assertTrue(Files.exists(dir.resolve(HASH + ".part")));
            cache.offer(otherHash, other.length, "ogg", CONNECTION);
            assertTrue(stuck.await(2, java.util.concurrent.TimeUnit.SECONDS));
            cache.clearPartials(); // the disconnect
            cache.close(); // and the game closing right after
            assertFalse(Files.exists(dir.resolve(HASH + ".part")), "the half-written file is gone");
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "a folder with an open file in it can't be moved there")
    void nothingIsDeletedThroughACacheFolderThatBecameALink(@TempDir Path dir) throws Exception {
        Path folder = dir.resolve("cache");
        FileCache cache = cache(folder);
        ask(cache, FILE, HASH, CONNECTION);
        cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION);
        cache.awaitIdle();
        Path real = Files.move(folder, dir.resolve("elsewhere"));
        Files.createSymbolicLink(folder, real);
        cache.close();
        assertTrue(Files.exists(real.resolve(HASH + ".part")), "not deleted through the link");
    }

    @Test
    void closingDeletesPartialDownloadsBeforeItReturns(@TempDir Path dir) throws Exception {
        FileCache cache = cache(dir);
        ask(cache, FILE, HASH, CONNECTION);
        cache.chunk(HASH, 0, 3, Arrays.copyOfRange(FILE, 0, 1000), CONNECTION);
        cache.awaitIdle();
        assertTrue(Files.exists(dir.resolve(HASH + ".part")));
        cache.close();
        try (var files = Files.list(dir)) {
            assertEquals(0, files.count(), "no half-written file left");
        }
    }

    @Test
    void deletingSavedSongsKeepsPromisedOnesAndOthersFiles(@TempDir Path dir) throws Exception {
        String wanted = "a".repeat(64), old = "b".repeat(64);
        Files.write(dir.resolve(old + ".wav"), new byte[20]);
        Files.write(dir.resolve("mine.ogg"), new byte[5]);
        FileCache cache = cache(dir);
        ask(cache, FILE, HASH, CONNECTION);
        send(cache, FILE, HASH, 1000, CONNECTION); // HAVE has promised this one
        cache.awaitIdle();
        assertEquals(new FileCache.Usage(2, FILE.length + 20, FileCache.DEFAULT_MAX_CACHE_BYTES), cache.usage().get());
        ask(cache, FILE, wanted, CONNECTION);
        assertEquals(new FileCache.Downloads(1, 0, FILE.length), cache.downloads());

        assertEquals(new FileCache.Cleared(1, 0, 1, 0, 0), cache.clear().get());
        assertTrue(Files.exists(dir.resolve(HASH + ".ogg")));
        assertTrue(Files.exists(dir.resolve("mine.ogg")));
        assertFalse(Files.exists(dir.resolve(old + ".wav")));
    }

    @Test
    void aPlayingFileSurvivesDeletingSavedSongs(@TempDir Path dir) throws Exception {
        Path cacheDir = Files.createDirectory(dir.resolve("cache"));
        Files.write(cacheDir.resolve(HASH + ".ogg"), FILE);
        FileCache cache = cache(cacheDir);
        cache.offer(HASH, FILE.length, "ogg", CONNECTION);
        cache.awaitIdle();
        cache.close();
        cache = cache(cacheDir);
        cache.offer(HASH, FILE.length, "ogg", CONNECTION);
        cache.awaitIdle();
        cache.hold(HASH);
        forgetPins(cache); // only the play keeps it
        assertEquals(new FileCache.Cleared(0, 1, 0, 0, 0), cache.clear().get());

    }

    @Test
    void aSongFromAFolderTakenOffTheListStaysForItsPromiseAndItsPlaysOnly(@TempDir Path dir) throws Exception {
        Path music = Files.createDirectory(dir.resolve("music"));
        Path song = Files.write(music.resolve("song.ogg"), "a song of my own".getBytes());
        String mine = MusicFolders.sha256(song);
        FileCache cache = cache(Files.createDirectory(dir.resolve("cache")));
        cache.folders(new MusicFolders(List.of(music)));
        cache.offer(mine, Files.size(song), "ogg", CONNECTION);
        cache.awaitIdle();
        cache.folders(new MusicFolders(List.of()));
        cache.awaitIdle();
        assertEquals(song, cache.file(mine), "promised: its PLAY may still come");

        cache.offer(mine, Files.size(song), "ogg", CONNECTION);
        cache.awaitIdle();
        assertEquals("WANT " + mine + "@first", replies.getLast(), "not found there again");
        assertEquals(song, cache.hold(mine));
        forgetPins(cache);
        assertEquals(song, cache.file(mine), "playing");
        cache.release(mine);
        assertEquals(null, cache.file(mine));
        assertTrue(Files.exists(song));
    }

    @Test
    void deletingSavedSongsLeavesWhatIsInAMusicFolder(@TempDir Path dir) throws Exception {
        Path cacheDir = Files.createDirectory(dir.resolve("cache"));
        Files.write(cacheDir.resolve(HASH + ".ogg"), FILE);
        FileCache cache = cache(cacheDir);
        Path link = Files.createSymbolicLink(dir.resolve("music"), cacheDir);
        for (Path listed : List.of(cacheDir, dir, link, cacheDir.resolve("../cache"))) {
            cache.folders(new MusicFolders(List.of(listed)));
            assertEquals(new FileCache.Cleared(0, 0, 0, 1, 0), cache.clear().get(), listed.toString());
        }
        cache.folders(new MusicFolders(List.of()));
        assertEquals(new FileCache.Cleared(1, 0, 0, 0, 0), cache.clear().get());
    }

    @Test
    void whatIsAskedOfAClosedCacheFailsRatherThanNeverComing(@TempDir Path dir) throws Exception {
        CountDownLatch busy = new CountDownLatch(1), go = new CountDownLatch(1);
        Files.write(dir.resolve(HASH + ".ogg"), FILE);
        FileCache cache = open(new FileCache(dir, new MusicFolders(List.of()), (connection, type, hash) -> {
            busy.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        cache.offer(HASH, FILE.length, "ogg", CONNECTION);
        busy.await();
        CompletableFuture<FileCache.Usage> queued = cache.usage();
        cache.close();
        CompletableFuture<FileCache.Cleared> refused = cache.clear();
        go.countDown();
        assertTrue(queued.isCompletedExceptionally());
        assertTrue(refused.isCompletedExceptionally());
    }

    private static void forgetPins(FileCache cache) throws Exception {
        java.lang.reflect.Field pinned = FileCache.class.getDeclaredField("pinned");
        pinned.setAccessible(true);
        ((Map<?, ?>) pinned.get(cache)).clear();
    }

    @Test
    void whyFilesWereKeptIsSaidInPlainWords() {
        assertEquals("", new FileCache.Cleared(3, 0, 0, 0, 0).kept());
        assertEquals("", new FileCache.Cleared(0, 1, 2, 0, 1).hint());
        assertEquals("Remove that folder from the list to delete them", new FileCache.Cleared(0, 0, 0, 2, 0).hint());
        assertEquals("Kept 1 playing now, 2 used in the last few minutes", new FileCache.Cleared(0, 1, 2, 0, 0).kept());
        assertEquals("Kept 1 in your music folders, 1 that couldn't be removed", new FileCache.Cleared(0, 0, 0, 1, 1).kept());
    }
}
