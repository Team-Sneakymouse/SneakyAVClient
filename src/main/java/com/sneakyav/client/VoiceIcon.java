package com.sneakyav.client;

import com.sneakyav.client.audio.IconButton;
import com.sneakyav.client.voice.VoiceClient;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

/**
 * The microphone at the bottom left for as long as the server has voice chat: green while the player is sent, grey while
 * it only listens for them, struck out while it's off.
 */
final class VoiceIcon {
    private VoiceIcon() { }

    static void register() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("sneakyavclient", "microphone"), VoiceIcon::draw);
    }

    private static void draw(GuiGraphicsExtractor graphics) {
        VoiceClient voice = VoiceClient.get();
        if (!voice.connected()) return;
        int x = 4, y = graphics.guiHeight() - 18;
        boolean on = voice.microphoneOn();
        graphics.text(Minecraft.getInstance().font, IconButton.microphone(), x, y + 2, voice.talking() ? 0xFF55FF55 : on ? 0xFFC0C0C0 : 0xFF808080);
        if (!on) for (int i = 0; i < 12; i++) graphics.fill(x + i, y + i, x + i + 1, y + i + 2, 0xFFE04040);
    }
}
