package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TakeOverTest {

    @Test
    void sneakySoundClientsSettingsAreTakenOverOnceAndNeverOverThisModsOwn(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("sneakysoundclient.properties"), "karaoke-latency-ms=200");
        Files.writeString(dir.resolve("sneakysoundclient-heard-sliders.txt"), "birds");
        Files.writeString(dir.resolve("sneakyavclient-heard-sliders.txt"), "music");
        Config.takeOver(dir);
        assertEquals("karaoke-latency-ms=200", Files.readString(dir.resolve("sneakyavclient.properties")));
        assertEquals("music", Files.readString(dir.resolve("sneakyavclient-heard-sliders.txt")));
        assertTrue(Files.notExists(dir.resolve("sneakyavclient-music-folders.txt")));
        assertTrue(Files.exists(dir.resolve("sneakysoundclient.properties")));

        Files.writeString(dir.resolve("sneakyavclient.properties"), "karaoke-latency-ms=90");
        Config.takeOver(dir);
        assertEquals("karaoke-latency-ms=90", Files.readString(dir.resolve("sneakyavclient.properties")));
    }
}
