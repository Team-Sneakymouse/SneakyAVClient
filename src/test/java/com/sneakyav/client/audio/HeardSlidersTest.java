package com.sneakyav.client.audio;

import com.sneakyav.client.audio.MixerModel.Sound;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class HeardSlidersTest {

    private List<String> server = List.of("music_royal", "vehicle_horn");

    private List<String> listed(HeardSliders sliders) {
        List<Sound> sounds = new ArrayList<>(List.of(new Sound("~other", "Everything else", "")));
        server.forEach(id -> sounds.add(new Sound(id, id, "")));
        return sliders.among(sounds, server).stream().map(Sound::id).toList();
    }

    @Test
    void aSliderIsListedOnceHeardAndFromThenOnWheneverTheServerHasIt(@TempDir Path dir) {
        Path file = dir.resolve("heard.txt");
        HeardSliders sliders = new HeardSliders(file);
        sliders.save(0L);
        assertEquals(List.of("~other"), listed(sliders));
        assertFalse(Files.exists(file));

        sliders.add("music_royal");
        assertEquals(List.of("~other", "music_royal"), listed(sliders));
        sliders.save(null);

        HeardSliders nextTime = new HeardSliders(file);
        assertEquals(List.of("~other", "music_royal"), listed(nextTime));
        server = List.of("secret");
        assertEquals(List.of("~other"), listed(nextTime), "gone with the server's");
        server = List.of("music_royal", "secret");
        assertEquals(List.of("~other", "music_royal"), listed(nextTime), "and back with it");
    }

    @Test
    void onlyWhatCanBeASlidersIdIsKept(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("heard.txt");
        Files.write(file, new byte[] {'b', 'i', 'r', 'd', 's', '\n', (byte) 0xFF, 'x', '\n'});
        HeardSliders sliders = new HeardSliders(file);
        for (String odd : List.of("", "Music", "two\nlines", "a".repeat(17), "music_royal")) sliders.add(odd);
        sliders.save(0L);
        assertEquals(List.of("birds", "music_royal"), Files.readAllLines(file));
    }

    @Test
    void aFileThatCantBeReadIsLeftAlone(@TempDir Path dir) throws Exception {
        Path file = Files.createDirectory(dir.resolve("heard.txt"));
        HeardSliders sliders = new HeardSliders(file);
        sliders.add("birds");
        sliders.save(null);
        assertEquals(List.of("~other"), listed(sliders));
        assertFalse(Files.exists(dir.resolve("heard.txt.tmp")));
    }
}
