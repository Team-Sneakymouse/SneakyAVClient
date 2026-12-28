package com.sneakyav.client;

import com.sneakyav.client.audio.IconButton;
import com.sneakyav.client.voice.VoiceClient;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

/**
 * The microphone at the bottom left for as long as the server has voice chat: green while the player is sent, grey while
 * it only listens for them, struck out while it's off. Vanished staff see a ghost beside it; while everyone nearby can hear
 * them all the same, that is a flashing orange sign which says so.
 */
final class VoiceIcon {
    private static final String AUDIBLE = "Vanished, but everyone hears you";

    private VoiceIcon() { }

    static void register() {
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("sneakyavclient", "microphone"), VoiceIcon::draw);
    }

    private static void draw(GuiGraphicsExtractor graphics) {
        VoiceClient voice = VoiceClient.get();
        if (!voice.connected()) return;
        int x = 4, y = graphics.guiHeight() - 18;
        if (voice.vanished()) {
            Font font = Minecraft.getInstance().font;
            boolean audible = voice.audible();
            if (audible) {
                int width = 34 + font.width(AUDIBLE);
                graphics.fill(x - 2, y - 2, x + width, y + 14, System.currentTimeMillis() % 1000 < 500 ? 0xFFE07000 : 0xFF904000);
                graphics.text(font, AUDIBLE, x + 31, y + 2, 0xFFFFFFFF);
            }
            graphics.text(font, IconButton.ghost(), x + 15, y + 2, audible ? 0xFFFFFFFF : 0xFFB9A0FF);
        }
        boolean on = voice.microphoneOn();
        graphics.text(Minecraft.getInstance().font, IconButton.microphone(), x, y + 2, voice.talking() ? 0xFF55FF55 : on ? 0xFFC0C0C0 : 0xFF808080);
        if (!on) for (int i = 0; i < 12; i++) graphics.fill(x + i, y + i, x + i + 1, y + i + 2, 0xFFE04040);
    }
}
