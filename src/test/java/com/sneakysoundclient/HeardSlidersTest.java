package com.sneakysoundclient;

import com.sneakysoundclient.MixerModel.Sound;
import com.sneakysoundclient.voice.VoiceChat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class HeardSlidersTest {

    private final Map<String, Double> playing = new HashMap<>();
    private List<String> server = List.of("music_royal", "vehicle_horn");
    private boolean levels = true;

    private final VoiceChat voice = (VoiceChat) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {VoiceChat.class},
        (proxy, method, args) -> switch (method.getName()) {
            case "categories" -> server;
            case "categoryLevels" -> levels;
            case "categoryLevel" -> playing.getOrDefault((String) args[0], -127.0);
            default -> throw new AssertionError(method.getName());
        });

    private List<String> listed(HeardSliders sliders) {
        List<Sound> sounds = new java.util.ArrayList<>(List.of(new Sound("~other", "Everything else", "")));
        server.forEach(id -> sounds.add(new Sound(id, id, "")));
        return sliders.among(sounds, voice).stream().map(Sound::id).toList();
    }

    @Test
    void aSliderIsListedOnceHeardAndFromThenOnWheneverTheServerHasIt(@TempDir Path dir) {
        Path file = dir.resolve("heard.txt");
        HeardSliders sliders = new HeardSliders(file);
        sliders.tick(voice, 0);
        assertEquals(List.of("~other"), listed(sliders));
        assertFalse(Files.exists(file));

        playing.put("vehicle_horn", -40.0);
        sliders.tick(voice, 1);
        playing.clear();
        sliders.add("music_royal"); // played by the mod itself
        sliders.tick(voice, 2);
        assertEquals(List.of("~other", "music_royal", "vehicle_horn"), listed(sliders));

        HeardSliders nextTime = new HeardSliders(file);
        assertEquals(List.of("~other", "music_royal", "vehicle_horn"), listed(nextTime));
        server = List.of("music_royal", "secret");
        assertEquals(List.of("~other", "music_royal"), listed(nextTime), "gone with the server's, and back with it");
    }

    @Test
    void onlyWhatCanBeASlidersIdIsKept(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("heard.txt");
        Files.writeString(file, "birds\nNot an id\n");
        HeardSliders sliders = new HeardSliders(file);
        for (String odd : List.of("", "Music", "two\nlines", "a".repeat(17), "music_royal")) sliders.add(odd);
        sliders.tick(voice, 0);
        assertEquals(List.of("birds", "music_royal"), Files.readAllLines(file));
    }

    @Test
    void everythingIsListedWhenVoiceChatCantSayWhatItPlays(@TempDir Path dir) {
        levels = false;
        HeardSliders sliders = new HeardSliders(dir.resolve("heard.txt"));
        sliders.tick(voice, 0);
        assertEquals(List.of("~other", "music_royal", "vehicle_horn"), listed(sliders));
    }
}
