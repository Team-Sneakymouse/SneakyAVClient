package com.sneakysoundclient.voice;

import com.sneakysoundclient.Karaoke;
import com.sneakysoundclient.SneakySoundClient;
import com.sneakysoundclient.VoiceOutput;
import de.maxhenkel.voicechat.api.VoicechatClientApi;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VolumeCategory;
import de.maxhenkel.voicechat.api.audiochannel.ClientStaticAudioChannel;
import de.maxhenkel.voicechat.api.events.ClientSoundEvent;
import de.maxhenkel.voicechat.api.events.ClientVoicechatConnectionEvent;
import de.maxhenkel.voicechat.api.events.ClientVoicechatInitializationEvent;
import de.maxhenkel.voicechat.api.events.EventRegistration;

import java.util.UUID;
import java.util.function.Consumer;

/** Simple Voice Chat entrypoint ("voicechat" in fabric.mod.json); only loaded when SVC is installed. */
public final class SvcPlugin implements VoicechatPlugin {

    public static final String CATEGORY = "sendsound";

    @Override
    public String getPluginId() {
        return SneakySoundClient.MOD_ID;
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(ClientVoicechatInitializationEvent.class, e -> install(e.getVoicechat()));
        registration.registerEvent(ClientVoicechatConnectionEvent.class, e -> {
            if (e.isConnected()) install(e.getVoicechat());
        });
        // Own mic PCM, 960 samples per 20 ms. Read only: the frame is not modified.
        registration.registerEvent(ClientSoundEvent.class, e -> Karaoke.onMicFrame(e.getRawAudio()));
    }

    private static void install(VoicechatClientApi api) {
        try {
            VolumeCategory category = api.volumeCategoryBuilder()
                    .setId(CATEGORY)
                    .setName("Send Sound")
                    .setDescription("Music and sounds played by the server (SneakySendSound)")
                    .build();
            api.registerClientVolumeCategory(category);
        } catch (RuntimeException e) {
            SneakySoundClient.LOGGER.warn("Could not register SVC volume category: {}", e.toString());
        }
        VoiceOutput.set(() -> {
            ClientStaticAudioChannel channel = api.createStaticAudioChannel(UUID.randomUUID());
            channel.setCategory(CATEGORY);
            Consumer<short[]> play = channel::play;
            return play;
        });
    }
}
