package com.sneakysoundclient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void whateverVoiceChatHandsOverIsKeptAsAVolumeThatCanBeWritten(@TempDir Path dir) throws Exception {
        for (double odd : new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -2, 9}) {
            double usable = Double.isFinite(odd) ? Math.clamp(odd, 0, GroupVolumes.MAX) : 1;
            GroupVolumes volumes = new GroupVolumes(Map.of(), Map.of());
            Double set = volumes.sync("music", "music", odd);
            assertEquals(usable, volumes.share("music"));
            assertEquals(usable, set, "and voice chat is given that instead");
            volumes.setGroup("music", odd);
            volumes.setShare("music_boss", odd);
            volumes.remember("slider:music", odd);
            assertEquals(usable, volumes.group("music"));
            assertEquals(usable, volumes.share("music_boss"));
            assertEquals(usable > 0 ? usable : 1, volumes.beforeMute("slider:music"));
            MixerVolumes.write(dir.resolve("mix.json"), volumes);
        }
    }

    @Test
    void whatAMutedRowGoesBackToMarksTheFileForWriting() {
        GroupVolumes volumes = new GroupVolumes(Map.of(), Map.of());
        volumes.remember("player:someone", 0.5);
        assertTrue(volumes.takeChanged());
    }

    @Test
    void aWriteThatWorkedLeavesNothingToWriteAndAFailedOneDoes(@TempDir Path dir) throws Exception {
        GroupVolumes volumes = new GroupVolumes(Map.of(), Map.of());
        volumes.remember("player:someone", 0.5);
        assertThrows(java.io.IOException.class, () -> MixerVolumes.write(dir.resolve("no/such/mix.json"), volumes));
        assertTrue(volumes.takeChanged());

        volumes.remember("player:someone", 0.5);
        MixerVolumes.write(dir.resolve("mix.json"), volumes);
        assertFalse(volumes.takeChanged());
    }
}
