package com.sneakyav.client.video.decode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Properties;

/**
 * Finds the native decoder. The mod never downloads natives: they come in the jar under {@code /natives/<platform>/},
 * listed with their SHA-256 in {@code /natives/natives.properties} ({@code <platform>.dav1d=<file> <sha256>}).
 *
 * <p>A library is extracted to {@code <cache>/<first 16 hex of its hash>/<file>} and its hash is checked every time
 * before it is loaded, on the bytes in the jar and again on the file on disk, so a corrupt or swapped file in the
 * cache is replaced rather than loaded. {@code -Dsneakyav.dav1d=/path} loads another build instead (developers).
 *
 * <p>Trust boundary: the library is checked and then loaded by path, so a process that can write the player's game
 * folder between the two could swap it. Such a process can already replace the mod jar itself, so the check guards
 * against corruption and stale files, not against local malware. On POSIX systems the cache folders and the file are
 * made owner-only, so other local users can't do it.
 */
public final class Natives {
    private Natives() { }

    public static final String INDEX = "/natives/natives.properties";

    /** Thrown when this platform has no usable decoder; the mod then tells the server it has no video. */
    public static final class Unavailable extends Exception {
        public Unavailable(String message) {
            super(message);
        }
    }

    /** {@code linux-x64}, {@code windows-x64}, {@code macos-arm64}, ...; null for a platform we never build for. */
    public static String platform(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT), arch = osArch.toLowerCase(Locale.ROOT);
        // macOS first: "darwin" contains "win"
        String o = os.contains("mac") || os.contains("darwin") ? "macos" : os.contains("win") ? "windows"
                : os.contains("linux") ? "linux" : null;
        String a = arch.equals("amd64") || arch.equals("x86_64") ? "x64"
                : arch.equals("aarch64") || arch.equals("arm64") ? "arm64" : null;
        return o == null || a == null ? null : o + "-" + a;
    }

    /** Path of a dav1d library ready to load. */
    public static Path dav1d(Path cacheDir) throws Unavailable {
        String override = System.getProperty("sneakyav.dav1d");
        if (override != null) return Path.of(override);
        String plat = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (plat == null) throw new Unavailable("no decoder for " + System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        Properties index = new Properties();
        try (InputStream in = Natives.class.getResourceAsStream(INDEX)) {
            if (in == null) throw new Unavailable("no natives index in the jar");
            index.load(in);
        } catch (IOException e) {
            throw new Unavailable("natives index: " + e);
        }
        String entry = index.getProperty(plat + ".dav1d");
        if (entry == null) throw new Unavailable("no dav1d for " + plat + " in this build");
        String[] parts = entry.trim().split("\\s+");
        if (parts.length != 2) throw new Unavailable("bad natives index entry for " + plat);
        String file = parts[0], sha = parts[1];
        try (InputStream in = Natives.class.getResourceAsStream("/natives/" + plat + "/" + file)) {
            if (in == null) throw new Unavailable("missing /natives/" + plat + "/" + file);
            return extract(in, file, sha, cacheDir);
        } catch (IOException e) {
            throw new Unavailable("extracting " + file + ": " + e);
        }
    }

    /**
     * Writes {@code resource} to the cache unless a file with the expected hash is already there. The jar's copy is
     * read and checked against {@code sha256} every time, cache or not (one read of a few MiB): a jar whose bundled
     * library doesn't match its index loads nothing. Replaces a cached file that doesn't match.
     */
    public static Path extract(InputStream resource, String file, String sha256, Path cacheDir) throws IOException, Unavailable {
        if (!file.matches("[A-Za-z0-9._-]{1,64}") || !sha256.matches("[0-9a-fA-F]{64}")) throw new Unavailable("bad natives entry");
        Path dir = cacheDir.resolve(sha256.substring(0, 16).toLowerCase(Locale.ROOT));
        Path out = dir.resolve(file);
        // owner-only first, also for a cache an older version made, then the hash: what is checked is what loads.
        // Fails closed: a linked folder or file, or one we can't make ours alone, means no video rather than a risk
        Files.createDirectories(dir);
        ownerOnly(cacheDir);
        ownerOnly(dir);
        if (Files.isSymbolicLink(out)) throw new Unavailable(out + " is a symbolic link");
        byte[] bytes = resource.readAllBytes();
        if (!sha256.equalsIgnoreCase(sha256(bytes))) throw new Unavailable("hash mismatch for " + file + " in the jar");
        if (Files.isRegularFile(out, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            ownerOnly(out);
            if (sha256.equalsIgnoreCase(sha256(Files.readAllBytes(out)))) return out;
        }
        Path tmp = Files.createTempFile(dir, file, ".part");
        try {
            Files.write(tmp, bytes);
            ownerOnly(tmp);
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
        if (!sha256.equalsIgnoreCase(sha256(Files.readAllBytes(out)))) throw new Unavailable("hash mismatch after writing " + out);
        return out;
    }

    private static final java.util.Set<java.nio.file.attribute.PosixFilePermission> OWNER_ONLY =
            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");

    /**
     * Makes {@code p} owner-only (rwx------) and checks it took: not a link, owned by this user, exactly those
     * permissions. Where the file system has no POSIX permissions (Windows: the game folder is per-user) nothing.
     */
    static void ownerOnly(Path p) throws Unavailable {
        if (Files.isSymbolicLink(p)) throw new Unavailable(p + " is a symbolic link");
        try {
            if (!Files.getFileStore(p).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) return;
            Files.setPosixFilePermissions(p, OWNER_ONLY);
            var attrs = Files.readAttributes(p, java.nio.file.attribute.PosixFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            String me = System.getProperty("user.name");
            if (!attrs.permissions().equals(OWNER_ONLY) || !attrs.owner().getName().equals(me))
                throw new Unavailable(p + " is " + attrs.owner().getName() + " " + java.nio.file.attribute.PosixFilePermissions.toString(attrs.permissions())
                        + ", not " + me + " rwx------");
        } catch (IOException | UnsupportedOperationException e) {
            throw new Unavailable("can't make " + p + " owner-only: " + e);
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
