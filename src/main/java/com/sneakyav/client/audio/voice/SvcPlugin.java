package com.sneakyav.client.audio.voice;

import com.sneakyav.client.audio.Karaoke;
import com.sneakyav.client.audio.AudioModule;
import com.sneakyav.client.audio.AudioType;
import com.sneakyav.client.audio.VoiceOutput;
import de.maxhenkel.voicechat.api.VoicechatClientApi;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.audiochannel.ClientStaticAudioChannel;
import de.maxhenkel.voicechat.api.events.ClientSoundEvent;
import de.maxhenkel.voicechat.api.events.ClientVoicechatConnectionEvent;
import de.maxhenkel.voicechat.api.events.ClientVoicechatInitializationEvent;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.OpenALSoundEvent;

import java.util.function.Consumer;

/** Simple Voice Chat entrypoint ("voicechat" in fabric.mod.json); only loaded when SVC is installed. */
public final class SvcPlugin implements VoicechatPlugin {

    /** SneakySendSound's own slider, which the server adds to the menu once something is heard on it. Never added here. */
    private static final String CATEGORY = "sendsound";

    /** Voice chat's output buffer unless the player changes it, in 20 ms packets. */
    private static final int USUAL_BUFFER = 5;
    /** The most it buffers with {@link AudioType#REDUCED}. */
    private static final int REDUCED_BUFFER = 3;

    /** Voice chat's own connection, from its connection events: while it's down, frames played are dropped. */
    private static volatile boolean connected;

    @Override
    public String getPluginId() {
        return AudioModule.MOD_ID;
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(ClientVoicechatInitializationEvent.class, e -> install(e.getVoicechat()));
        registration.registerEvent(ClientVoicechatConnectionEvent.class, e -> {
            connected = e.isConnected();
            if (e.isConnected()) install(e.getVoicechat());
        });
        // Every bit of sound voice chat plays, on its sound threads
        registration.registerEvent(OpenALSoundEvent.Post.class, e -> {
            if (e.getCategory() != null) AudioModule.heard(e.getCategory());
        });
        // Own mic PCM, 960 samples per 20 ms, as SVC is about to send it. Read only: the frame is not modified. SVC
        // calls listeners highest priority first and stops at the first that cancels: at the lowest priority we see
        // the frame last, with others' changes, and not at all if one of them cancelled it (SVC then sends nothing).
        registration.registerEvent(ClientSoundEvent.class, e -> {
            if (!e.isCancelled()) Karaoke.onMicFrame(e.getRawAudio());
        }, Integer.MIN_VALUE);
    }

    private static void install(VoicechatClientApi api) {
        // SVC's API has no way to close a channel: each slot keeps one id, and its channel is made once per install
        ClientStaticAudioChannel[] channels = new ClientStaticAudioChannel[8];
        VoiceOutput.set(new VoiceOutput() {
            @Override
            public Consumer<short[]> channel(int slot) {
                synchronized (channels) {
                    if (channels[slot] == null) {
                        channels[slot] = api.createStaticAudioChannel(VoiceOutput.slotId(slot));
                        channels[slot].setCategory(CATEGORY);
                    }
                    return channels[slot]::play;
                }
            }

            @Override
            public String notReady() {
                if (api.isDisabled()) return "voice chat is turned off";
                if (!connected) return "voice chat is not connected";
                return null;
            }

            @Override
            public float volume(String slider) {
                if (notReady() != null) return 0f;
                double overall = api.getClientConfig().getDouble("voice_chat_volume", 1.0);
                return (float) (overall * api.getVolumeConfig().getCategoryVolume(slider));
            }

            @Override
            public String device() {
                return api.getClientConfig().getString("speaker", null);
            }

            @Override
            public AudioType audioType() {
                return AudioType.of(api.getClientConfig().getString("audio_type", ""));
            }

            @Override
            public long laterThanUsualNanos() {
                int buffer = api.getClientConfig().getInt("output_buffer_size", USUAL_BUFFER);
                if (audioType() == AudioType.REDUCED) buffer = Math.min(buffer, REDUCED_BUFFER);
                return (buffer - USUAL_BUFFER) * 20_000_000L;
            }
        });
    }
}
