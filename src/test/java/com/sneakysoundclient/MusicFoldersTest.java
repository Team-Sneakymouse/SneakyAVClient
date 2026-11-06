package com.sneakysoundclient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MusicFoldersTest {

    @TempDir
    Path dir;

    private Path write(String name, byte[] bytes) throws Exception {
        Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.write(file, bytes);
    }

    @Test
    void findsTheExactFileInASubfolder() throws Exception {
        byte[] song = "the server's song".getBytes();
        Path file = write("albums/boss/Theme.OGG", song);
        write("albums/other.ogg", "something else entirely".getBytes());
        MusicFolders folders = new MusicFolders(List.of(dir));
        assertEquals(file, folders.find(MusicFolders.sha256(file), song.length));
    }

    @Test
    void theSameSizeWithOtherBytesIsNotAMatch() throws Exception {
        Path server = write("server/song.ogg", "AAAA".getBytes());
        String hash = MusicFolders.sha256(server);
        Files.delete(server);
        write("mine/song.ogg", "BBBB".getBytes());
        assertNull(new MusicFolders(List.of(dir)).find(hash, 4));
    }

    @Test
    void onlyAudioFilesAreConsidered() throws Exception {
        byte[] song = "song bytes".getBytes();
        Path notes = write("notes.txt", song);
        assertNull(new MusicFolders(List.of(dir)).find(MusicFolders.sha256(notes), song.length));
    }

    @Test
    void songsAddedLaterAreFoundAfterTheRescanWait() throws Exception {
        AtomicLong now = new AtomicLong();
        MusicFolders folders = new MusicFolders(List.of(dir), now::get);
        byte[] song = "added while playing".getBytes();
        Path elsewhere = Files.write(Files.createTempFile("song", ".ogg"), song);
        String hash = MusicFolders.sha256(elsewhere);
        assertNull(folders.find(hash, song.length));
        Path added = write("new.ogg", song);
        assertNull(folders.find(hash, song.length), "no rewalk within a minute");
        now.addAndGet(MusicFolders.RESCAN_NANOS + 1);
        assertEquals(added, folders.find(hash, song.length));
    }

    @Test
    void aMissingFolderIsSkipped() throws Exception {
        byte[] song = "x".getBytes();
        Path file = write("a.wav", song);
        MusicFolders folders = new MusicFolders(List.of(dir.resolve("gone"), dir));
        assertEquals(file, folders.find(MusicFolders.sha256(file), 1));
    }

    @Test
    void theListFileTakesOneFolderALineWithCommentsAndQuotes() {
        List<Path> folders = MusicFolders.parse(List.of(
                "# a comment",
                "",
                "  C:\\Users\\me\\Music  ",
                "\"D:\\Songs With Spaces\""));
        assertEquals(List.of(Path.of("C:\\Users\\me\\Music"), Path.of("D:\\Songs With Spaces")), folders);
    }
}
