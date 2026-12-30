package com.sneakyav.client.audio;

import com.mojang.blaze3d.platform.InputConstants;
import com.sneakyav.client.audio.voice.VoiceChat;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

import java.util.function.BooleanSupplier;

/**
 * The key that opens the audio menu: voice chat's own menu key, V unless the player changed it. With voice chat its
 * mapping is used as it is, and its presses are taken before voice chat looks (at the start of the tick), so nothing
 * is rebound and without this mod voice chat is as before. Without voice chat the same mapping is made here, so a
 * saved binding carries over.
 */
final class AudioKey {

    private static final String NAME = "key.voice_chat";

    private AudioKey() {
    }

    static void register() {
        if (VoiceChat.get() == null) {
            KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(AudioModule.MOD_ID, "main"));
            // By name: the code for V differs between the versions this one jar runs on
            KeyMappingHelper.registerKeyMapping(new KeyMapping(NAME, InputConstants.getKey("key.keyboard.v").getValue(), category));
        }
        ClientTickEvents.START_CLIENT_TICK.register(AudioKey::tick);
    }

    private static void tick(Minecraft client) {
        if (client.player == null || client.gui.screen() != null) return;
        KeyMapping key = KeyMapping.get(NAME);
        if (key == null) return;
        VoiceChat voice = VoiceChat.get();
        boolean open = voice == null ? take(false, () -> true, key::consumeClick)
                : take(client.hasAltDown(), voice::setupFinished, key::consumeClick);
        if (open) client.gui.setScreen(new AudioScreen(null));
    }

    /**
     * Whether the presses are ours, taking them if so. Left for voice chat, untouched: with Alt held (its debug
     * overlay, and with Ctrl too its setup reset), and while its first-time setup is unfinished.
     */
    static boolean take(boolean alt, BooleanSupplier setupFinished, BooleanSupplier consumeClick) {
        if (alt || !setupFinished.getAsBoolean()) return false;
        boolean pressed = false;
        while (consumeClick.getAsBoolean()) pressed = true;
        return pressed;
    }
}
