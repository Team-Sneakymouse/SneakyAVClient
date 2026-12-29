package com.sneakyav.client.voice;

import com.sneakyav.client.api.HeldKey;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundSource;

/** Voice chat's keys, none set at first: talk, whisper and shout while held, and mute. Its tick also keeps up with Master Volume. */
public final class VoiceKeys {
    private VoiceKeys() { }

    public static void register() {
        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("sneakyavclient", "voice"));
        KeyMapping talk = key("push_to_talk", category), whisper = key("whisper", category), shout = key("shout", category), mute = key("mute", category);
        HeldKey talks = new HeldKey(talk), whispers = new HeldKey(whisper), shouts = new HeldKey(shout);
        VoiceClient voice = VoiceClient.get();
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            voice.master = client.options.getSoundSourceVolume(SoundSource.MASTER);
            voice.tick(client);
            voice.talkKey = talks.tick(client);
            voice.whisperKey = whispers.tick(client);
            voice.shoutKey = shouts.tick(client);
            boolean pressed = false;
            while (mute.consumeClick()) pressed = true;
            if (!pressed || !voice.connected()) return;
            voice.microphoneOn(!voice.microphoneOn());
            if (client.player != null) client.player.sendOverlayMessage(Component.literal(voice.microphoneOn() ? "Microphone on" : "Microphone muted"));
        });
    }

    /** Told once the server starts voice chat, on servers where the player hasn't turned the microphone on. */
    public static void welcome() {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || !VoiceClient.get().newHere()) return;
        KeyMapping menu = KeyMapping.get("key.voice_chat");
        client.player.sendSystemMessage(Component.literal("This server has voice chat. Your microphone is off until you turn it on in the audio menu")
                .append(menu == null || menu.isUnbound() ? Component.empty() : Component.literal(" (").append(menu.getTranslatedKeyMessage()).append(")")).append("."));
    }

    private static KeyMapping key(String name, KeyMapping.Category category) {
        return KeyMappingHelper.registerKeyMapping(new KeyMapping("key.sneakyavclient." + name, InputConstants.UNKNOWN.getValue(), category));
    }
}
