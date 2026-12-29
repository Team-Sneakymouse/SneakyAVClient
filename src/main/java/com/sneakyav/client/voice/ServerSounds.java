package com.sneakyav.client.voice;

import com.sneakyav.client.audio.MixerModel;
import com.sneakyav.client.audio.voice.SoundVolumes;
import com.sneakyav.protocol.VoiceMessage;

import java.util.Comparator;
import java.util.List;

/** The sounds a server plays over our own voice chat, for the audio menu. Their volumes are kept by id, for every server. */
final class ServerSounds implements SoundVolumes {
    private final VoiceClient voice;
    private volatile List<VoiceMessage.Slider> sliders = List.of();

    ServerSounds(VoiceClient voice) {
        this.voice = voice;
    }

    void sliders(List<VoiceMessage.Slider> sliders) {
        this.sliders = sliders;
    }

    @Override
    public boolean soundsSupported() {
        return true;
    }

    @Override
    public List<MixerModel.Sound> sounds() {
        return sliders.stream().map(s -> new MixerModel.Sound(s.id(), s.name(), s.description()))
                .sorted(Comparator.comparing(MixerModel.Sound::name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    @Override
    public List<String> categories() {
        return sliders.stream().map(VoiceMessage.Slider::id).toList();
    }

    @Override
    public double categoryVolume(String category) {
        return voice.settings.soundVolume(category);
    }

    @Override
    public void categoryVolume(String category, double volume) {
        voice.settings.soundVolume(category, (float) volume);
    }

    @Override
    public void saveCategories() {
        voice.settings.save();
    }

    @Override
    public boolean categoryLevels() {
        return true;
    }

    @Override
    public double categoryLevel(String category) {
        float db = voice.levelOfSound(category);
        return db > Level.SILENT ? db : -127;
    }

    @Override
    public double overallVolume() {
        return 1;
    }
}
