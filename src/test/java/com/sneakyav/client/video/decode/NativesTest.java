package com.sneakyav.client.video.decode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NativesTest {
    static final byte[] LIB = "pretend this is a shared library".getBytes();
    static final String SHA = Natives.sha256(LIB);

    @Test
    void platformNames() {
        assertEquals("linux-x64", Natives.platform("Linux", "amd64"));
        assertEquals("linux-arm64", Natives.platform("Linux", "aarch64"));
        assertEquals("windows-x64", Natives.platform("Windows 11", "amd64"));
        assertEquals("macos-arm64", Natives.platform("Mac OS X", "aarch64"));
        assertEquals("macos-x64", Natives.platform("Mac OS X", "x86_64"));
        assertEquals("macos-arm64", Natives.platform("Darwin", "arm64")); // contains "win": macOS must be checked first
        assertNull(Natives.platform("Linux", "x86"));
        assertNull(Natives.platform("FreeBSD", "amd64"));
    }

    @Test
    void extractsOnceAndReusesAGoodCopy(@TempDir Path cache) throws Exception {
        Path out = Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", SHA, cache);
        assertArrayEquals(LIB, Files.readAllBytes(out));
        assertEquals(cache.resolve(SHA.substring(0, 16)).resolve("libdav1d.so.7"), out);
        // a good copy is used as it is, but only for a jar whose own copy matches its index too
        Path again = Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", SHA, cache);
        assertEquals(out, again);
        assertThrows(Natives.Unavailable.class, () -> Natives.extract(new ByteArrayInputStream(new byte[0]), "libdav1d.so.7", SHA, cache));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "no POSIX permissions")
    void aCacheAnOlderVersionLeftOpenIsMadeOwnerOnly(@TempDir Path cache) throws Exception {
        Path out = Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", SHA, cache);
        var open = java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x");
        for (Path p : new Path[]{cache, out.getParent(), out}) Files.setPosixFilePermissions(p, open);
        Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", SHA, cache); // the good copy is reused
        var ownerOnly = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
        for (Path p : new Path[]{cache, out.getParent(), out}) assertEquals(ownerOnly, Files.getPosixFilePermissions(p), p.toString());
    }

    @Test
    void aLinkedCacheFolderOrFileIsRefused(@TempDir Path tmp) throws Exception {
        Path real = Files.createDirectory(tmp.resolve("real"));
        Path linked = Files.createSymbolicLink(tmp.resolve("cache"), real);
        assertThrows(Natives.Unavailable.class, () -> Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", SHA, linked));

        Path cache = Files.createDirectory(tmp.resolve("cache2"));
        Path dir = Files.createDirectories(cache.resolve(SHA.substring(0, 16)));
        Path elsewhere = Files.write(tmp.resolve("elsewhere.so"), LIB);
        Files.createSymbolicLink(dir.resolve("libdav1d.so.7"), elsewhere);
        assertThrows(Natives.Unavailable.class, () -> Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", SHA, cache));
    }

    @Test
    void replacesATamperedCopyInTheCache(@TempDir Path cache) throws Exception {
        Path out = Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", SHA, cache);
        Files.write(out, "something else".getBytes());
        Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", SHA, cache);
        assertArrayEquals(LIB, Files.readAllBytes(out));
    }

    @Test
    void refusesBytesThatDoNotMatchTheIndex(@TempDir Path cache) {
        assertThrows(Natives.Unavailable.class,
                () -> Natives.extract(new ByteArrayInputStream("other".getBytes()), "libdav1d.so.7", SHA, cache));
        assertThrows(Natives.Unavailable.class,
                () -> Natives.extract(new ByteArrayInputStream(LIB), "../evil.so", SHA, cache));
        assertThrows(Natives.Unavailable.class,
                () -> Natives.extract(new ByteArrayInputStream(LIB), "libdav1d.so.7", "abc", cache));
    }
}
