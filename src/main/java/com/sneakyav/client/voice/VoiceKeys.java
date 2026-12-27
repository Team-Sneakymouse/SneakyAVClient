package com.sneakyav.client.voice;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/** Voice chat's keys, none set at first: talk, whisper and shout while held, and mute. */
public final class VoiceKeys {
    private VoiceKeys() { }

    public static void register() {
        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("sneakyavclient", "voice"));
        KeyMapping talk = key("push_to_talk", category), whisper = key("whisper", category), shout = key("shout", category), mute = key("mute", category);
        VoiceClient voice = VoiceClient.get();
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            voice.talkKey = talk.isDown();
            voice.whisperKey = whisper.isDown();
            voice.shoutKey = shout.isDown();
            boolean pressed = false;
            while (mute.consumeClick()) pressed = true;
            if (!pressed || !voice.connected()) return;
            voice.muted(!voice.settings.muted);
            if (client.player != null) client.player.sendOverlayMessage(Component.literal(voice.settings.muted ? "Microphone muted" : "Microphone on"));
        });
    }

    private static KeyMapping key(String name, KeyMapping.Category category) {
        return KeyMappingHelper.registerKeyMapping(new KeyMapping("key.sneakyavclient." + name, InputConstants.UNKNOWN.getValue(), category));
    }
}
