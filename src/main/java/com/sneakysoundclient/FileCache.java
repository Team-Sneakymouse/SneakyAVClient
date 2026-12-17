package com.sneakysoundclient;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.regex.Pattern;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <gameDir>/sneakysendsound-cache/<hash>.<ext>, with OFFER/CHUNK handling. All disk work runs on one IO thread.
 *
 * <p>A file is downloaded only after this client asked for it (WANT, for an OFFER on the same connection), up to the
 * size the OFFER gave. Chunks are written to a temp file as they come, in order, with the hash worked out on the way,
 * so a download holds one chunk in memory at a time. Every chunk waiting for the IO thread counts against
 * {@link #MAX_QUEUED_BYTES}, at least {@link #MIN_CHUNK_CHARGE} each, so tiny chunks can't pile up either. A download
 * with no chunk for {@link #IDLE_NANOS} gives up its slot. A verified file counts only while it's still where it was,
 * at the size it had.
 *
 * <p>Only files this cache made (a hash and one of our extensions) are ever deleted. Temp files are made new, never
 * through a link, and a cache folder that is a link isn't written to. Files promised with HAVE or playing are kept for
 * a while ({@link #pin}); the quota counts downloads in progress at their offered size.
 */
public final class FileCache {

    static final long MAX_FILE_BYTES = 256L << 20;
    static final int MAX_CHUNK_BYTES = 512 << 10;
    static final int MAX_DOWNLOADS = 4;
    static final long MAX_QUEUED_BYTES = 16L << 20;
    static final int MAX_QUEUED_OFFERS = 16;
    static final long DEFAULT_MAX_CACHE_BYTES = 1L << 30;
    static final int MIN_CHUNK_CHARGE = 4096;
    static final long IDLE_NANOS = 30_000_000_000L;
    /** How long a file stays after HAVE promised it: time for its PLAY to come. */
    static final long PROMISED_NANOS = 5 * 60_000_000_000L;
    private static final Pattern OWN = Pattern.compile("[0-9a-f]{64}\\.(ogg|wav)");
    private static final Pattern TEMP = Pattern.compile("[0-9a-f]{64}\\.(part|tmp)");

    /** Sends HAVE or WANT for a hash, on the connection the request came from (only if it's still the current one). */
    public interface Reply {
        void send(Object connection, int type, String hash);
    }

    /** A verified file: where it is and how big it was. */
    private record Stored(Path path, long size, boolean ours) {
    }

    /** A file asked for on one connection; its fields are the IO thread's. */
    private static final class Download {
        final String hash;
        final long size;
        final String ext;
        final Object connection;
        int count = -1;
        int next;
        long written;
        MessageDigest digest;
        Path tmp;
        OutputStream out;
        /** When it was asked for or last got a chunk; set on the network thread. */
        volatile long active = System.nanoTime();

        Download(String hash, long size, String ext, Object connection) {
            this.hash = hash;
            this.size = size;
            this.ext = ext;
            this.connection = connection;
        }
    }

    private final Path dir;
    private final MusicFolders folders;
    private final Reply reply;
    private final long maxCacheBytes;
    private final long idleNanos;
    private final Map<String, Stored> verified = new ConcurrentHashMap<>();
    /** Added and finished on the IO thread; dropped from any thread (a disconnect), which its queued chunks then see. */
    private final Map<String, Download> downloads = new ConcurrentHashMap<>();
    /** Hashes not to evict until the given System.nanoTime(). */
    private final Map<String, Long> pinned = new ConcurrentHashMap<>();
    /** Goes up on every disconnect: an OFFER queued before one is for a connection that's gone. */
    private volatile int generation;
    private final AtomicLong queuedBytes = new AtomicLong();
    private final AtomicLong queuedOffers = new AtomicLong();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SneakySoundClient cache");
        t.setDaemon(true);
        return t;
    });

    public FileCache(Path dir, MusicFolders folders, Reply reply) {
        this(dir, folders, reply, DEFAULT_MAX_CACHE_BYTES, IDLE_NANOS);
    }

    FileCache(Path dir, MusicFolders folders, Reply reply, long maxCacheBytes, long idleNanos) {
        this.dir = dir;
        this.folders = folders;
        this.reply = reply;
        this.maxCacheBytes = maxCacheBytes;
        this.idleNanos = idleNanos;
        io.execute(this::removeTemps);
    }

    /** OFFER on {@code connection}: answer HAVE if a verified copy is in the cache or the player's music folders, else WANT. */
    public void offer(String hash, long size, String ext, Object connection) {
        String safeHash = hash.toLowerCase();
        // only the types a server sends, so a cached file can't be named like a temp file the quota skips
        if (!safeHash.matches("[0-9a-f]{64}") || !(ext.equals("ogg") || ext.equals("wav")) || size < 0 || size > MAX_FILE_BYTES) return;
        if (queuedOffers.incrementAndGet() > MAX_QUEUED_OFFERS) {
            queuedOffers.decrementAndGet();
            return;
        }
        int asked = generation;
        io.execute(() -> {
            queuedOffers.decrementAndGet();
            if (generation != asked) return; // disconnected since
            if (have(safeHash, size, ext)) {
                pin(safeHash, PROMISED_NANOS);
                reply.send(connection, SneakySoundClient.HAVE, safeHash);
                return;
            }
            expire();
            Download old = downloads.get(safeHash);
            if (old != null && old.connection == connection && old.size == size) {
                reply.send(connection, SneakySoundClient.WANT, safeHash); // asked again: the server may start over
                return;
            }
            if (old != null) discard(old);
            if (downloads.size() >= MAX_DOWNLOADS) {
                SneakySoundClient.LOGGER.warn("Already downloading {} files: {} not asked for", MAX_DOWNLOADS, safeHash);
                return;
            }
            if (Files.isSymbolicLink(dir)) {
                SneakySoundClient.LOGGER.warn("The cache folder {} is a link: nothing is downloaded into it", dir);
                return;
            }
            Download download = new Download(safeHash, size, ext, connection);
            downloads.put(safeHash, download);
            if (evict(null) > maxCacheBytes) { // room for it before it comes, or no download
                SneakySoundClient.LOGGER.warn("No room in the cache for {} ({} bytes): not asked for", safeHash, size);
                discard(download);
                return;
            }
            reply.send(connection, SneakySoundClient.WANT, safeHash);
        });
    }

    /** Downloads that stopped getting chunks (the server gave up on them) free their slot. On the IO thread. */
    private void expire() {
        long now = System.nanoTime();
        for (Download d : List.copyOf(downloads.values())) {
            if (now - d.active > idleNanos) {
                SneakySoundClient.LOGGER.info("Download {} got nothing for {} ms: dropped", d.hash, idleNanos / 1_000_000L);
                discard(d);
            }
        }
    }

    /** Keeps a file out of eviction for {@code nanos} from now (or longer, if already pinned so). */
    public void pin(String hash, long nanos) {
        long until = System.nanoTime() + nanos;
        pinned.merge(hash, until, (a, b) -> a - b > 0 ? a : b);
    }

    private boolean isPinned(String hash, long now) {
        Long until = pinned.get(hash);
        if (until == null) return false;
        if (until - now > 0) return true;
        pinned.remove(hash, until);
        return false;
    }

    private boolean have(String hash, long size, String ext) {
        Stored stored = verified.get(hash);
        if (stored != null && stored.size == size && still(stored)) {
            if (stored.ours) touch(stored.path);
            return true;
        }
        verified.remove(hash);
        Path file = path(hash, ext);
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == size && MusicFolders.sha256(file).equals(hash)) {
                verified.put(hash, new Stored(file, size, true));
                touch(file);
                return true;
            }
        } catch (IOException ignored) {
        }
        Path own = folders.find(hash, size);
        if (own == null) return false;
        SneakySoundClient.LOGGER.info("Playing {} from your music folder instead of downloading it", own);
        verified.put(hash, new Stored(own, size, false));
        return true;
    }

    private static boolean still(Stored stored) {
        try {
            LinkOption[] options = stored.ours ? new LinkOption[] {LinkOption.NOFOLLOW_LINKS} : new LinkOption[0];
            return Files.isRegularFile(stored.path, options) && Files.size(stored.path) == stored.size;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * CHUNK on {@code connection}, for a file asked for there. Chunks go in order: a repeat is skipped, a gap ends the
     * download. A chunk count that differs from the download in progress means a server that splits files differently
     * is sending it again: start over with its chunks. Once the file is complete, checked and stored, HAVE goes back on
     * that connection.
     */
    public void chunk(String hash, int index, int count, byte[] data, Object connection) {
        Download download = downloads.get(hash.toLowerCase());
        if (download == null || download.connection != connection) return; // not asked for, or not here
        if (count <= 0 || index < 0 || index >= count || data.length > MAX_CHUNK_BYTES) return;
        download.active = System.nanoTime();
        long charge = Math.max(data.length, MIN_CHUNK_CHARGE);
        if (queuedBytes.addAndGet(charge) > MAX_QUEUED_BYTES) {
            queuedBytes.addAndGet(-charge);
            SneakySoundClient.LOGGER.warn("Download {} is arriving faster than it can be written: dropped", download.hash);
            downloads.remove(download.hash, download);
            io.execute(() -> discard(download));
            return;
        }
        io.execute(() -> {
            try {
                write(download, index, count, data);
            } catch (IOException e) {
                SneakySoundClient.LOGGER.warn("Could not write {}: {}", download.hash, e.toString());
                discard(download);
            } finally {
                queuedBytes.addAndGet(-charge);
            }
        });
    }

    private void write(Download d, int index, int count, byte[] data) throws IOException {
        if (downloads.get(d.hash) != d) return; // dropped meanwhile
        if (d.count != count) {
            closeQuietly(d);
            d.count = count;
            d.next = 0;
            d.written = 0;
            d.digest = newDigest();
        }
        if (index < d.next) return; // a repeat: the server is sending it again
        if (index > d.next || d.written + data.length > d.size) {
            SneakySoundClient.LOGGER.warn("Download {} doesn't add up (chunk {} of {}): dropped", d.hash, index, count);
            discard(d);
            return;
        }
        if (d.out == null) {
            Files.createDirectories(dir);
            if (Files.isSymbolicLink(dir)) throw new IOException("the cache folder is a link");
            d.tmp = dir.resolve(d.hash + ".part");
            Files.deleteIfExists(d.tmp); // left by a crash, or whatever is there: not followed
            d.out = Files.newOutputStream(d.tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        }
        d.out.write(data);
        d.digest.update(data);
        d.written += data.length;
        if (++d.next < count) return;
        d.out.close();
        d.out = null;
        downloads.remove(d.hash, d);
        if (d.written != d.size || !HexFormat.of().formatHex(d.digest.digest()).equals(d.hash)) {
            SneakySoundClient.LOGGER.warn("Downloaded file {} failed its hash check", d.hash);
            Files.deleteIfExists(d.tmp);
            return;
        }
        Path file = path(d.hash, d.ext);
        try {
            Files.move(d.tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(d.tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        verified.put(d.hash, new Stored(file, d.size, true));
        pin(d.hash, PROMISED_NANOS);
        reply.send(d.connection, SneakySoundClient.HAVE, d.hash);
        evict(file);
    }

    /** Drops downloads in progress (a disconnect): a server sends what it was sending again when asked again. */
    public void clearPartials() {
        generation++;
        List<Download> gone = new ArrayList<>(downloads.values());
        downloads.clear();
        io.execute(() -> gone.forEach(this::discard));
    }

    /** The verified file, in the cache or a music folder, or null if it isn't here (yet, or any more). */
    public Path file(String hash) {
        Stored stored = verified.get(hash);
        if (stored == null) return null;
        if (still(stored)) return stored.path;
        verified.remove(hash, stored);
        return null;
    }

    /** Waits for the IO thread to finish what's queued now. For tests. */
    void awaitIdle() throws InterruptedException, ExecutionException {
        io.submit(() -> { }).get();
    }

    private void discard(Download d) {
        downloads.remove(d.hash, d);
        closeQuietly(d);
    }

    private static void closeQuietly(Download d) {
        try {
            if (d.out != null) d.out.close();
            if (d.tmp != null) Files.deleteIfExists(d.tmp);
        } catch (IOException ignored) {
        }
        d.out = null;
        d.tmp = null;
    }

    /**
     * Over the quota (downloads in progress counted at their offered size), the cached files used longest ago go:
     * only ours, never {@code keep} or a pinned one. A file that can't be deleted is skipped. Returns the total left,
     * which pinned files can keep over the quota: then nothing more is downloaded until they can go.
     */
    private long evict(Path keep) {
        long total = 0;
        for (Download d : downloads.values()) total += d.size;
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return total;
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path file : stream) {
                if (!OWN.matcher(file.getFileName().toString()).matches() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                files.add(file);
                total += size(file);
            }
        } catch (IOException e) {
            SneakySoundClient.LOGGER.warn("Could not tidy the cache: {}", e.toString());
            return total;
        }
        files.sort(Comparator.comparing(FileCache::lastUsed));
        long now = System.nanoTime();
        for (Path file : files) {
            if (total <= maxCacheBytes) break;
            String name = file.getFileName().toString();
            if (file.equals(keep) || isPinned(name.substring(0, name.indexOf('.')), now)) continue;
            long size = size(file);
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                SneakySoundClient.LOGGER.warn("Could not remove {} from the cache: {}", file.getFileName(), e.toString());
                continue;
            }
            total -= size;
            verified.values().removeIf(s -> s.path.equals(file));
        }
        return total;
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    private static FileTime lastUsed(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }

    /** A cached file was used: it's the last to go when the cache is full. */
    private static void touch(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException ignored) {
        }
    }

    /** Half-written downloads left by a crash: ours only. */
    private void removeTemps() {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path file : stream) {
                if (TEMP.matcher(file.getFileName().toString()).matches()) Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            SneakySoundClient.LOGGER.warn("Could not tidy the cache: {}", e.toString());
        }
    }

    private Path path(String hash, String ext) {
        return dir.resolve(hash + "." + ext);
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
