package com.sneakyav.client.audio;

import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.network.chat.Component;

/** A button on Minecraft's Options screen for the menu, also before joining a server and without Mod Menu. */
final class SettingsButton {

    private SettingsButton() {
    }

    static void register() {
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof OptionsScreen)) return;
            Screens.getWidgets(screen).add(Button.builder(Component.literal("SneakyAV..."), b -> client.gui.setScreen(new AudioScreen(screen)))
                    .bounds(6, 6, 80, 20).tooltip(Tooltip.create(Component.literal("Voice chat, video, downloads and memory: SneakyAVClient's settings"))).build());
        });
    }
}
