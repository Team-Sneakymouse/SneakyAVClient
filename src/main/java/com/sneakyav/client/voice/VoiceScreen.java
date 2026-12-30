package com.sneakyav.client.voice;

import com.sneakyav.client.audio.Canvas;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import java.util.function.Supplier;

/** Voice chat's settings, and the microphone test: a level meter, and hearing yourself as others do. */
public final class VoiceScreen extends Screen {
    private static final int TRACK = 0xFF202020, QUIET = 0xFF707070, TALKING = 0xFF3C8F4A, LOUD = 0xFFB04030, MARK = 0xFFFFFFFF;
    private static final float METER_BOTTOM = VoiceSettings.LEAST_THRESHOLD;

    private final Screen parent;
    private final VoiceClient voice = VoiceClient.get();
    private final List<Runnable> refresh = new ArrayList<>();

    public VoiceScreen(Screen parent) {
        super(Component.literal("Voice chat"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        refresh.clear();
        voice.watched = true;
        VoiceSettings s = voice.settings;
        int w = Math.min(width - 30, 310), x = (width - w) / 2, half = (w - 4) / 2, y = Math.max(6, height / 2 - 112);

        line(x, y, w, () -> "Voice chat: " + voice.connection()
                + (voice.master > 0 ? "" : ", but Master Volume is off"));
        y += 14;
        Button mine = button(x, y, half, () -> !voice.connected() ? "Your microphone: per server" : "Your microphone: " + (voice.microphoneOn() ? "on" : voice.newHere() ? "off here" : "muted"), null, () -> voice.microphoneOn(!voice.microphoneOn()));
        if (!voice.connected()) mine.setTooltip(Tooltip.create(Component.literal("Each server hears you only once you turn your microphone on there. Then it is remembered.")));
        refresh.add(() -> mine.active = voice.connected());
        button(x + half + 4, y, half, () -> "Voices: " + (s.deafened ? "muted" : "on"), null, () -> voice.deafened(!s.deafened));
        y += 24;
        button(x, y, w, () -> "Microphone: " + (s.microphone.isEmpty() ? "System default" : s.microphone.replaceFirst("^OpenAL Soft on (?=.)", "")),
                "Click for the next one", this::nextMicrophone);
        y += 24;
        button(x, y, half, () -> "Talk: " + (s.pushToTalk ? "while a key is held" : "when you speak"),
                "The keys for talking, whispering and shouting are in Options, Controls, Key Binds.", () -> s.pushToTalk = !s.pushToTalk);
        button(x + half + 4, y, half, () -> "Remove noise: " + (s.suppressNoise ? "on" : "off"),
                "Takes fans, keyboards and other noise out of your voice. Turn it off to play music or an instrument.", () -> s.suppressNoise = !s.suppressNoise);
        y += 24;
        slider(x, y, w, s.micVolume, VoiceSettings.QUIETEST_MIC, VoiceSettings.LOUDEST_MIC,
                v -> "Microphone volume: " + (v > 0 ? "+" : "") + Math.round(v) + " dB", v -> s.micVolume = Math.round(v));
        y += 24;
        slider(x, y, w, s.threshold, VoiceSettings.LEAST_THRESHOLD, VoiceSettings.MOST_THRESHOLD,
                v -> "Counts as speaking from: " + Math.round(v) + " dB", v -> s.threshold = Math.round(v));
        y += 24;
        int meterY = y;
        addRenderableWidget(new Canvas(x, meterY, w, 8, graphics -> {
            graphics.fill(x, meterY, x + w, meterY + 8, TRACK);
            float level = voice.level;
            int color = level > -6 ? LOUD : level >= s.threshold ? TALKING : QUIET;
            graphics.fill(x, meterY, x + Math.round(w * meter(level)), meterY + 8, color);
            int mark = x + Math.round(w * meter(s.threshold));
            graphics.fill(mark, meterY - 1, mark + 1, meterY + 9, MARK);
        }));
        y += 12;
        button(x, y, w, this::testLabel, "Records you for 5 seconds and plays it back, only to you. It is never sent or saved.", () -> {
            if (voice.test.state() == MicTest.State.OFF) voice.test.start();
            else voice.stopTest();
        });
        y += 22;
        line(x, y, w, () -> voice.noMicrophone ? "No microphone found. Does the launcher have permission to use it?"
                : voice.test.verdict() == null ? "" : voice.test.verdict().text);
        y += 14;
        button(x + half + 4, y, half, () -> "Walls and echo: " + (s.acoustics ? "on" : "off"),
                "Walls muffle voices and sounds, and large rooms echo.", () -> s.acoustics = !s.acoustics);
        slider(x, y, half, s.volume, 0, VoiceSettings.LOUDEST, v -> "Everyone's voices: " + Math.round(v * 100) + "%", v -> s.volume = (float) v);
        addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose()).bounds(width / 2 - 100, height - 24, 200, 20).build());
        refresh.forEach(Runnable::run);
    }

    private static float meter(float db) {
        return Math.clamp((db - METER_BOTTOM) / -METER_BOTTOM, 0, 1);
    }

    private String testLabel() {
        return switch (voice.test.state()) {
            case OFF -> "Test microphone";
            case RECORDING -> "Speak now... " + (5 - (int) (voice.test.progress() * 5));
            case PLAYING -> "This is how you sound";
        };
    }

    private void nextMicrophone() {
        List<String> names = new ArrayList<>(MicInput.names());
        names.addFirst("");
        voice.settings.microphone = names.get((names.indexOf(voice.settings.microphone) + 1) % names.size());
    }

    private void line(int x, int y, int w, Supplier<String> text) {
        StringWidget line = new StringWidget(Component.literal(text.get()), font).setMaxWidth(w, StringWidget.TextOverflow.SCROLLING);
        line.setPosition(x, y);
        refresh.add(() -> line.setMessage(Component.literal(text.get())));
        addRenderableWidget(line);
    }

    private Button button(int x, int y, int w, Supplier<String> label, String tooltip, Runnable press) {
        Button button = addRenderableWidget(Button.builder(Component.empty(), b -> press.run()).bounds(x, y, w, 20).build());
        if (tooltip != null) button.setTooltip(Tooltip.create(Component.literal(tooltip)));
        refresh.add(() -> button.setMessage(Component.literal(label.get())));
        return button;
    }

    private void slider(int x, int y, int w, float value, float least, float most, DoubleFunction<String> label, DoubleConsumer set) {
        addRenderableWidget(new AbstractSliderButton(x, y, w, 20, Component.empty(), (value - least) / (most - least)) {
            {
                updateMessage();
            }

            private double now() {
                return least + value * (most - least);
            }

            @Override
            protected void updateMessage() {
                setMessage(Component.literal(label.apply(now())));
            }

            @Override
            protected void applyValue() {
                set.accept(now());
            }
        });
    }

    @Override
    public void tick() {
        refresh.forEach(Runnable::run);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    /** However it closes, also when the server or a disconnect closes it. */
    @Override
    public void removed() {
        voice.watched = false;
        voice.stopTest();
        voice.settings.save();
    }
}
