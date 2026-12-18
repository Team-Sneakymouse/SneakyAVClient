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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <gameDir>/sneakysendsound-cache/<hash>.<ext>, with OFFER/CHUNK handling. All disk work runs on one IO thread.
 *
 * <p>A file is downloaded only after this client asked for it (WANT, for an OFFER on the same connection), up to the
 * size the OFFER gave. Chunks are written to a temp file as they come, in order, with the hash worked out on the way,
 * so a download holds one chunk in memory at a time. Every chunk waiting for the IO thread counts against
 * {@link #MAX_QUEUED_BYTES}, at least {@link #MIN_CHUNK_CHARGE} each, so tiny chunks can't pile up either. A download
 * that takes no chunk for {@link #IDLE_NANOS} (checked now and then) gives up its slot. A download finishes only if no
 * disconnect came since it was asked for. A verified file counts only while it's still where it was, at the size it
 * had.
 *
 * <p>Only files this cache made (a hash and one of our extensions) are ever deleted. Temp files are made new, never
 * through a link, and nothing is read, written or deleted while the cache folder is a link (checked before each
 * operation). That keeps out mistakes and other programs' links, not a local attacker who can change the folder
 * between the check and the use: such an attacker already runs as the player. Files promised with HAVE are kept for a
 * while ({@link #pin}), and files playing for as long as they play ({@link #hold}); the quota counts downloads in
 * progress at their offered size.
 */
public final class FileCache {

    /** The protocol's largest file, 256 MiB (the server's MAX_OFFER_BYTES): a bigger OFFER is ignored. */
    static final long MAX_FILE_BYTES = 256L << 20;
    /** The protocol's largest CHUNK data, 512 KiB (the server never makes a bigger one): a bigger chunk is dropped. */
    static final int MAX_CHUNK_BYTES = 512 << 10;
    static final int MAX_DOWNLOADS = 4;
    static final long MAX_QUEUED_BYTES = 16L << 20;
    static final int MAX_QUEUED_OFFERS = 16;
    static final long DEFAULT_MAX_CACHE_BYTES = 1L << 30;
    /** Every file counts as at least this much against the quota: about 4096 files at most in the default 1 GiB. */
    static final long MIN_FILE_CHARGE = 256 * 1024;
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

    /**
     * A verified file: where it is and how big it was. {@code unlisted}: in a music folder taken off the list, so it is
     * only for what was already promised it or is playing it.
     */
    private record Stored(Path path, long size, boolean ours, boolean unlisted) {
    }

    /** A file asked for on one connection; its fields are the IO thread's. */
    private static final class Download {
        final String hash;
        final long size;
        final String ext;
        final Object connection;
        /** The cache's generation when it was asked for: a disconnect since means it isn't kept. */
        final int generation;
        int count = -1;
        int next;
        volatile long written;
        MessageDigest digest;
        /** Its temp file and stream; guarded by the download, as {@link FileCache#close()} lets go of them on its own thread. */
        Path tmp;
        OutputStream out;
        /** Let go of for good: no stream is opened for it any more. Guarded by the download. */
        boolean gone;
        /** When it was asked for or last took a chunk. */
        volatile long active = System.nanoTime();

        Download(String hash, long size, String ext, Object connection, int generation) {
            this.hash = hash;
            this.size = size;
            this.ext = ext;
            this.connection = connection;
            this.generation = generation;
        }
    }

    private final Path dir;
    /** IO thread only, once made. */
    private MusicFolders folders;
    private final Reply reply;
    private final long maxCacheBytes;
    private final long minCharge;
    private final long idleNanos;
    /**
     * What the cached files count for, as the last look through the folder found and changed since by what this stored
     * and deleted; -1 before the first look. Only for skipping that look while it's under the quota. IO thread only.
     */
    private long knownStored = -1;
    private final Map<String, Stored> verified = new ConcurrentHashMap<>();
    /** Added and finished on the IO thread; dropped from any thread (a disconnect), which its queued chunks then see. */
    private final Map<String, Download> downloads = new ConcurrentHashMap<>();
    /** Hashes not to evict until the given System.nanoTime(). */
    private final Map<String, Long> pinned = new ConcurrentHashMap<>();
    /** Hashes held by plays, and how many times. Guarded by this, as is deleting a file. */
    private final Map<String, Integer> held = new HashMap<>();
    /** Goes up on every disconnect: an OFFER queued or a download asked for before one is for a connection that's gone. */
    private volatile int generation;
    private final AtomicLong queuedBytes = new AtomicLong();
    private final AtomicLong queuedOffers = new AtomicLong();
    /** Results asked for and not given yet. */
    private final Set<CompletableFuture<?>> waiting = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SneakySoundClient cache");
        t.setDaemon(true);
        return t;
    });

    public FileCache(Path dir, MusicFolders folders, Reply reply) {
        this(dir, folders, reply, DEFAULT_MAX_CACHE_BYTES, IDLE_NANOS);
    }

    FileCache(Path dir, MusicFolders folders, Reply reply, long maxCacheBytes, long idleNanos) {
        this(dir, folders, reply, maxCacheBytes, idleNanos, maxCacheBytes == DEFAULT_MAX_CACHE_BYTES ? MIN_FILE_CHARGE : 0);
    }

    FileCache(Path dir, MusicFolders folders, Reply reply, long maxCacheBytes, long idleNanos, long minCharge) {
        this.minCharge = minCharge;
        this.dir = dir;
        this.folders = folders;
        this.reply = reply;
        this.maxCacheBytes = maxCacheBytes;
        this.idleNanos = idleNanos;
        onIo(this::removeTemps);
        long every = Math.max(1_000_000L, Math.min(idleNanos / 2, 5_000_000_000L));
        io.scheduleWithFixedDelay(() -> {
            try {
                expire();
            } catch (RuntimeException e) {
                SneakySoundClient.LOGGER.warn("Could not expire downloads: {}", e.toString());
            }
        }, every, every, TimeUnit.NANOSECONDS);
    }

    /** Whether the cache folder is a link: then nothing is done in it. */
    private boolean linked() {
        if (!Files.isSymbolicLink(dir)) return false;
        SneakySoundClient.LOGGER.warn("The cache folder {} is a link: not used", dir);
        return true;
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
        onIo(() -> {
            queuedOffers.decrementAndGet();
            if (generation != asked) return; // disconnected since
            if (have(safeHash, size, ext)) {
                if (generation != asked) return; // disconnected while it was being checked
                pin(safeHash, PROMISED_NANOS);
                reply.send(connection, SneakySoundClient.HAVE, safeHash);
                return;
            }
            expire();
            // OFFERed again, on this connection too: the server sends it from the start, so this starts from empty.
            // Kept, the old progress would skip the chunks resent as repeats, and those wouldn't keep it alive.
            Download old = downloads.get(safeHash);
            if (old != null) discard(old);
            if (downloads.size() >= MAX_DOWNLOADS) {
                // the slots are full of downloads the server may have given up on: the one that has gone longest
                // without a chunk makes room (it's asked for again if it's still wanted)
                Download stalest = downloads.values().stream().min(Comparator.comparingLong(d -> d.active - System.nanoTime())).orElseThrow();
                SneakySoundClient.LOGGER.info("Already downloading {} files: {} dropped for {}", MAX_DOWNLOADS, stalest.hash, safeHash);
                discard(stalest);
            }
            if (linked()) return;
            Download download = new Download(safeHash, size, ext, connection, asked);
            // published only if no disconnect came while the files were hashed: checked in one step with
            // clearPartials, before it takes room or evicts anything
            synchronized (this) {
                if (generation != asked) return;
                downloads.put(safeHash, download);
            }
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
        if (linked()) return false;
        Stored stored = verified.get(hash);
        if (stored == null || !stored.unlisted) { // an unlisted one isn't offered again, or promised any longer
            if (stored != null && stored.size == size && still(stored)) {
                if (stored.ours) touch(stored.path);
                return true;
            }
            verified.remove(hash);
        }
        Path file = path(hash, ext);
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == size && MusicFolders.sha256(file).equals(hash)) {
                verified.put(hash, new Stored(file, size, true, false));
                touch(file);
                return true;
            }
        } catch (IOException ignored) {
        }
        Path own = folders.find(hash, size);
        if (own == null) return false;
        SneakySoundClient.LOGGER.info("Playing {} from your music folder instead of downloading it", own);
        verified.put(hash, new Stored(own, size, false, false));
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
        long charge = Math.max(data.length, MIN_CHUNK_CHARGE);
        if (queuedBytes.addAndGet(charge) > MAX_QUEUED_BYTES) {
            queuedBytes.addAndGet(-charge);
            SneakySoundClient.LOGGER.warn("Download {} is arriving faster than it can be written: dropped", download.hash);
            downloads.remove(download.hash, download);
            onIo(() -> discard(download));
            return;
        }
        onIo(() -> {
            try {
                write(download, index, count, data);
            } catch (IOException e) {
                // a stream closed under it by close() or a disconnect isn't worth a word; anything else is
                boolean gone;
                synchronized (download) {
                    gone = download.gone;
                }
                if (!gone) SneakySoundClient.LOGGER.warn("Could not write {}: {}", download.hash, e.toString());
                discard(download);
            } finally {
                queuedBytes.addAndGet(-charge);
            }
        });
    }

    private void write(Download d, int index, int count, byte[] data) throws IOException {
        if (downloads.get(d.hash) != d) return; // dropped meanwhile
        if (d.count != count) {
            closeQuietly(d, false);
            d.count = count;
            d.next = 0;
            d.written = 0;
            d.digest = newDigest();
        }
        // waiting for chunk 0 (new, or started over): a later chunk is from the transfer before, still on its way when
        // the file was OFFERed again; not a gap, skipped until this transfer's chunk 0 comes
        if (d.next == 0 && index != 0) return;
        if (index < d.next) return; // a repeat: the server is sending it again
        if (index > d.next || d.written + data.length > d.size) {
            SneakySoundClient.LOGGER.warn("Download {} doesn't add up (chunk {} of {}): dropped", d.hash, index, count);
            discard(d);
            return;
        }
        if (Files.isSymbolicLink(dir)) throw new IOException("the cache folder is a link");
        OutputStream out;
        synchronized (d) {
            if (d.gone) return;
            if (d.out == null) {
                Files.createDirectories(dir);
                if (Files.isSymbolicLink(dir)) throw new IOException("the cache folder is a link");
                d.tmp = dir.resolve(d.hash + ".part");
                Files.deleteIfExists(d.tmp); // left by a crash, or whatever is there: not followed
                d.out = Files.newOutputStream(d.tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            }
            out = d.out;
        }
        out.write(data);
        d.digest.update(data);
        d.written += data.length;
        d.active = System.nanoTime(); // only a chunk taken counts as progress
        if (++d.next < count) return;
        synchronized (d) {
            if (d.gone) return; // closed meanwhile: its file is gone
            d.out = null;
        }
        out.close();
        if (d.written != d.size || !HexFormat.of().formatHex(d.digest.digest()).equals(d.hash)) {
            SneakySoundClient.LOGGER.warn("Downloaded file {} failed its hash check", d.hash);
            discard(d);
            return;
        }
        Path file = path(d.hash, d.ext);
        // kept only if no disconnect came since it was asked for: checked and stored in one step with clearPartials
        synchronized (this) {
            if (d.generation != generation || downloads.get(d.hash) != d) {
                discard(d);
                return;
            }
            downloads.remove(d.hash, d);
            try {
                Files.move(d.tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(d.tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            verified.put(d.hash, new Stored(file, d.size, true, false));
            pin(d.hash, PROMISED_NANOS);
            if (knownStored >= 0) knownStored += charge(d.size); // a file replaced in place counts twice: a look sorts it
        }
        reply.send(d.connection, SneakySoundClient.HAVE, d.hash);
        evict(file);
    }

    /** On the IO thread; nothing once {@link #close()}d. */
    private boolean onIo(Runnable task) {
        try {
            io.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return false; // closed: the game is shutting down
        }
    }

    /**
     * The game is closing (or a test is done with it): downloads in progress are closed and their temp files deleted
     * before this returns, then the thread stops; nothing more is stored or answered.
     */
    public void close() {
        List<Download> gone;
        synchronized (this) {
            generation++;
            gone = new ArrayList<>(downloads.values());
            downloads.clear();
        }
        // here, whatever the IO thread is doing: a write still queued finds its download gone, one under way its
        // stream closed (quietly), and a finished one isn't kept (the generation moved on)
        gone.forEach(d -> closeQuietly(d, true));
        io.shutdownNow();
        // whoever waits for work that was still queued hears it won't happen
        waiting.forEach(result -> result.completeExceptionally(new CancellationException("the cache is closed")));
    }

    /** Drops downloads in progress (a disconnect): a server sends what it was sending again when asked again. */
    public void clearPartials() {
        List<Download> gone;
        synchronized (this) {
            generation++;
            gone = new ArrayList<>(downloads.values());
            downloads.clear();
        }
        // here, as close() does: nothing is left queued that a close right after could cancel
        gone.forEach(d -> closeQuietly(d, true));
    }

    /**
     * The verified file, kept from now until {@link #release}: eviction leaves it alone. Null if it isn't here (yet, or
     * any more); then there's nothing to release.
     */
    public synchronized Path hold(String hash) {
        if (Files.isSymbolicLink(dir)) return null;
        Path file = file(hash);
        if (file != null) held.merge(hash, 1, Integer::sum);
        return file;
    }

    public synchronized void release(String hash) {
        held.computeIfPresent(hash, (h, n) -> n > 1 ? n - 1 : null);
    }

    /** The verified file, in the cache or a music folder, or null if it isn't here (yet, or any more). */
    public Path file(String hash) {
        Stored stored = verified.get(hash);
        if (stored == null) return null;
        if (still(stored) && !(stored.unlisted && !wanted(hash))) return stored.path;
        verified.remove(hash, stored);
        return null;
    }

    /** Whether a HAVE's promise or a play still needs the file. */
    private synchronized boolean wanted(String hash) {
        return held.containsKey(hash) || isPinned(hash, System.nanoTime());
    }

    /** Downloads in progress: how many, and the bytes so far of their offered total. */
    public record Downloads(int count, long done, long total) {
    }

    public Downloads downloads() {
        int count = 0;
        long done = 0, total = 0;
        for (Download d : downloads.values()) {
            count++;
            done += d.written;
            total += d.size;
        }
        return new Downloads(count, done, total);
    }

    /** The saved files: how many, their bytes, and the most they may take. */
    public record Usage(int files, long bytes, long limit) {
    }

    /** Looks through the folder on the IO thread. Fails if it can't be read. */
    public CompletableFuture<Usage> usage() {
        return fromIo(() -> {
            long bytes = 0;
            List<Path> files = ownFiles();
            for (Path file : files) bytes += size(file);
            return new Usage(files.size(), bytes, maxCacheBytes);
        });
    }

    /**
     * What deleting the saved files did. Kept: {@code playing} ones, {@code recent} ones (promised to the server in the
     * last few minutes), ones in a music folder, and ones the disk wouldn't remove.
     */
    public record Cleared(int removed, int playing, int recent, int inMusicFolders, int failed) {

        /** Why files were kept, in the player's words; empty if none were. */
        String kept() {
            List<String> why = new ArrayList<>();
            if (playing > 0) why.add(playing + " playing now");
            if (recent > 0) why.add(recent + " used in the last few minutes");
            if (inMusicFolders > 0) why.add(inMusicFolders + " in your music folders");
            if (failed > 0) why.add(failed + " that couldn't be removed");
            return why.isEmpty() ? "" : "Kept " + String.join(", ", why);
        }

        /** What the player can do about kept files, empty if there is nothing to do. */
        String hint() {
            return inMusicFolders > 0 ? "Remove that folder from the list to delete them" : "";
        }
    }

    /**
     * Deletes the saved files, with eviction's guards: only ours, never one a play holds or HAVE promised, nor one inside
     * a music folder (the cache folder may be listed as one). Downloads in progress are left alone.
     */
    public CompletableFuture<Cleared> clear() {
        return fromIo(() -> {
            int removed = 0, playing = 0, recent = 0, listed = 0, failed = 0;
            long now = System.nanoTime();
            for (Path file : ownFiles()) {
                String name = file.getFileName().toString();
                String hash = name.substring(0, name.indexOf('.'));
                boolean theirs = folders.reaches(file);
                synchronized (this) { // as in evict: no play takes hold of it between the check and the delete
                    if (theirs) {
                        listed++;
                        continue;
                    }
                    if (held.containsKey(hash)) {
                        playing++;
                        continue;
                    }
                    if (isPinned(hash, now)) {
                        recent++;
                        continue;
                    }
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException e) {
                        SneakySoundClient.LOGGER.warn("Could not remove {} from the cache: {}", name, e.toString());
                        failed++;
                        continue;
                    }
                    verified.values().removeIf(s -> s.path.equals(file));
                    removed++;
                }
            }
            knownStored = -1;
            return new Cleared(removed, playing, recent, listed, failed);
        });
    }

    /** The files this cache made, none while the folder is a link or isn't there. On the IO thread. */
    private List<Path> ownFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        if (linked() || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return files;
        try (DirectoryStream<Path> stream = lister.open(dir)) {
            for (Path file : stream) {
                if (OWN.matcher(file.getFileName().toString()).matches() && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) files.add(file);
            }
        }
        return files;
    }

    /**
     * New music folders, from now on: a folder that's gone isn't searched, and a song found there is kept only until the
     * promise of it runs out and no play holds it.
     */
    public void folders(MusicFolders next) {
        onIo(() -> {
            folders = next;
            verified.replaceAll((hash, s) -> s.ours ? s : new Stored(s.path, s.size, false, !next.covers(s.path)));
        });
    }

    private interface IoWork<T> {
        T run() throws IOException;
    }

    private <T> CompletableFuture<T> fromIo(IoWork<T> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        waiting.add(result); // before it's queued, so a close either sees it or refuses the work
        result.whenComplete((done, failed) -> waiting.remove(result));
        boolean queued = onIo(() -> {
            try {
                result.complete(work.run());
            } catch (IOException | RuntimeException e) {
                SneakySoundClient.LOGGER.warn("Could not look through the cache: {}", e.toString());
                result.completeExceptionally(e);
            }
        });
        if (!queued) result.completeExceptionally(new CancellationException("the cache is closed"));
        return result;
    }

    /** Waits for the IO thread to finish what's queued now. For tests. */
    void awaitIdle() throws InterruptedException, ExecutionException {
        io.submit(() -> { }).get();
    }

    private void discard(Download d) {
        downloads.remove(d.hash, d);
        closeQuietly(d, true);
    }

    /** Closes its stream and deletes its temp file, unless the cache folder has become a link; {@code forGood}: no new one. */
    private void closeQuietly(Download d, boolean forGood) {
        OutputStream out;
        Path tmp;
        synchronized (d) {
            if (forGood) d.gone = true;
            out = d.out;
            tmp = d.tmp;
            d.out = null;
            d.tmp = null;
        }
        try {
            if (out != null) out.close();
        } catch (IOException ignored) {
        }
        try {
            if (tmp != null && !Files.isSymbolicLink(dir)) Files.deleteIfExists(tmp);
        } catch (IOException ignored) {
        }
    }

    /** Opens the cache folder's listing. A seam for tests: a folder that can't be listed. */
    interface Lister {
        DirectoryStream<Path> open(Path dir) throws IOException;
    }

    volatile Lister lister = Files::newDirectoryStream;

    /**
     * Over the quota (downloads in progress counted at their offered size), the cached files used longest ago go:
     * only ours, never {@code keep} or a pinned one. A file that can't be deleted is skipped. Returns the total left,
     * which pinned files can keep over the quota: then nothing more is downloaded until they can go. A look through
     * the folder that fails returns more than any quota: nothing new is downloaded until one works. Known to be under
     * the quota (by what this cache stored since its last look), it doesn't look; files changed in the folder by
     * something else meanwhile aren't seen until the next look.
     *
     * <p>Unlike {@link #clear}, this doesn't skip files inside a music folder, on purpose: our hash-named files are our
     * downloads, and keeping them for a listed parent folder would fill the cache once and then stop every download.
     */
    private long evict(Path keep) {
        // under the quota by what's known: no need to look through (and sort) the whole folder
        if (knownStored >= 0 && knownStored + reserved() <= maxCacheBytes) return knownStored + reserved();
        long stored = 0;
        if (linked() || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return reserved();
        long started = System.nanoTime();
        pinned.entrySet().removeIf(e -> e.getValue() - started <= 0); // expired pins go here, not only when looked up
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = lister.open(dir)) {
            for (Path file : stream) {
                if (!OWN.matcher(file.getFileName().toString()).matches() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                files.add(file);
                stored += charge(size(file));
            }
        } catch (IOException e) {
            // what's stored is unknown: no room is taken for anything new until a look works
            SneakySoundClient.LOGGER.warn("Could not tidy the cache: {}", e.toString());
            knownStored = -1;
            return Long.MAX_VALUE;
        }
        scans++;
        files.sort(Comparator.comparing(FileCache::lastUsed));
        beforeEvicting.run();
        long now = System.nanoTime();
        for (Path file : files) {
            String name = file.getFileName().toString();
            String hash = name.substring(0, name.indexOf('.'));
            if (file.equals(keep)) continue;
            long size = charge(size(file));
            synchronized (this) { // a play can't take hold of it between the check and the delete
                // the need worked out again here, under clearPartials' lock: a disconnect since frees its downloads' room
                if (stored + reserved() <= maxCacheBytes) break;
                if (isPinned(hash, now) || held.containsKey(hash)) continue;
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    SneakySoundClient.LOGGER.warn("Could not remove {} from the cache: {}", file.getFileName(), e.toString());
                    continue;
                }
                verified.values().removeIf(s -> s.path.equals(file));
                stored -= size;
            }
        }
        knownStored = stored;
        return stored + reserved();
    }

    /** What a file of {@code size} bytes counts for against the quota. */
    private long charge(long size) {
        return Math.max(size, minCharge);
    }

    /** Looks through the folder so far, and pins kept. For tests. */
    int scans;

    int pinnedCount() {
        return pinned.size();
    }

    /** Room held for downloads in progress, at their offered sizes. */
    private synchronized long reserved() {
        long total = 0;
        for (Download d : downloads.values()) total += charge(d.size);
        return total;
    }

    /** Runs after eviction has looked through the folder, before it deletes anything. For tests. */
    Runnable beforeEvicting = () -> { };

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

    /**
     * Half-written downloads left by a crash: ours only. The folder swapped for a link after the check is the local
     * race the class comment accepts: whoever can do that already runs as the player.
     */
    private void removeTemps() {
        if (linked() || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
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
