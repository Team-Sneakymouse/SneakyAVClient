package com.sneakysoundclient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MixerVolumesTest {

    @Test
    void theOldMixersFileIsReadAndWhatMutedRowsGoBackToIsKept(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("sneakyvoicemixer.json");
        Files.writeString(file, "{ \"groups\": { \"music\": 0.5 }, \"shares\": { \"music_brickton\": 0.25 } }");
        GroupVolumes volumes = MixerVolumes.read(file);
        assertEquals(0.5, volumes.group("music"));
        assertEquals(0.25, volumes.share("music_brickton"));
        assertEquals(Map.of(), volumes.muted());

        volumes.remember("group:music", 0.5);
        volumes.setGroup("music", 0);
        MixerVolumes.write(file, volumes);
        GroupVolumes again = MixerVolumes.read(file);
        assertEquals(0, again.group("music"));
        assertEquals(0.5, again.beforeMute("group:music"));
        assertEquals(0.25, again.share("music_brickton"));
    }
}
