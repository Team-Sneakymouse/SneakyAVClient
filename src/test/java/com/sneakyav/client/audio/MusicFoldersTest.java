package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void addingAndRemovingFoldersKeepsTheComments() throws Exception {
        Path list = Files.write(dir.resolve("folders.txt"), List.of("# my songs", "", "\"/music/a b\"", "/music/b"));
        assertEquals(List.of(Path.of("/music/a b"), Path.of("/music/b"), Path.of("/music/c")),
                Config.editFolders(list, lines -> MusicFolders.with(lines, Path.of("/music/c"))));
        Config.editFolders(list, lines -> MusicFolders.with(lines, Path.of("/music/b")));
        Config.editFolders(list, lines -> MusicFolders.without(lines, Path.of("/music/a b")));
        assertEquals(List.of("# my songs", "", "/music/b", Path.of("/music/c").toString()), Files.readAllLines(list));
    }

    @Test
    void aSavedHeadphoneDelayKeepsTheRestOfTheFile() throws Exception {
        Path file = Files.writeString(dir.resolve("mod.properties"), "other=1\nkaraoke-latency-ms=163\n");
        Config.storeKaraokeLatency(file, 200);
        java.util.Properties props = new java.util.Properties();
        try (java.io.Reader reader = Files.newBufferedReader(file)) {
            props.load(reader);
        }
        assertEquals("200", props.getProperty("karaoke-latency-ms"));
        assertEquals("1", props.getProperty("other"));
    }

    @Test
    void aRootHasNoNameToBeAudioBy() {
        assertFalse(MusicFolders.isAudio(dir.getRoot()));
    }

    @Test
    void aSettingsFileWithABrokenEscapeIsLeftAsItIs() throws Exception {
        Path file = write("broken.properties", "karaoke-latency-ms=200\nnote=\\uZZZZ\n".getBytes());
        byte[] before = Files.readAllBytes(file);
        assertThrows(java.io.IOException.class, () -> Config.storeKaraokeLatency(file, 100));
        assertArrayEquals(before, Files.readAllBytes(file));
    }

    @Test
    void aLongPathLosesItsStartNotTheFoldersName() {
        String path = "C:\\Users\\someone\\Music\\Lords of Minecraft";
        assertEquals(path, MusicFolders.shortened(path, "\\", text -> true));
        assertEquals("...\\Music\\Lords of Minecraft", MusicFolders.shortened(path, "\\", text -> text.length() <= 30));
        assertEquals("...of Minecraft", MusicFolders.shortened(path, "\\", text -> text.length() <= 15));
    }

    @Test
    void aDelaySetWithNoMouseReleaseIsWrittenByTheNextSave() throws Exception {
        Path file = dir.resolve("delay.properties");
        int before = Config.karaokeLatencyMs;
        try {
            Config.karaokeLatency(230); // as the arrow keys do
            assertEquals(230, Config.karaokeLatencyMs, "at once");
            assertFalse(Files.exists(file));
            Config.saveKaraokeLatency(() -> file); // what closing the menu does
            java.util.Properties props = new java.util.Properties();
            try (var in = Files.newBufferedReader(file)) {
                props.load(in);
            }
            assertEquals("230", props.getProperty("karaoke-latency-ms"));
            Files.delete(file);
            Config.saveKaraokeLatency(() -> file);
            assertFalse(Files.exists(file), "nothing new to write");
        } finally {
            Config.karaokeLatencyMs = before;
        }
    }

    @Test
    void aDelayThatCouldntBeWrittenIsTriedAgain() throws Exception {
        Path inTheWay = Files.write(dir.resolve("a-file"), new byte[1]);
        Path file = dir.resolve("retry.properties");
        int before = Config.karaokeLatencyMs;
        try {
            Config.karaokeLatency(240);
            Config.saveKaraokeLatency(() -> inTheWay.resolve("in-a-file.properties"));
            Config.saveKaraokeLatency(() -> file);
            assertTrue(Files.readString(file).contains("karaoke-latency-ms=240"));
        } finally {
            Config.karaokeLatencyMs = before;
        }
    }
}
