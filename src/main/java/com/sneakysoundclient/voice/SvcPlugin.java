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
        // Own mic PCM, 960 samples per 20 ms, as SVC is about to send it. Read only: the frame is not modified. SVC
        // calls listeners highest priority first and stops at the first that cancels: at the lowest priority we see
        // the frame last, with others' changes, and not at all if one of them cancelled it (SVC then sends nothing).
        registration.registerEvent(ClientSoundEvent.class, e -> {
            if (!e.isCancelled()) Karaoke.onMicFrame(e.getRawAudio());
        }, Integer.MIN_VALUE);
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
        VoiceOutput.set(new VoiceOutput() {
            @Override
            public Consumer<short[]> openChannel() {
                ClientStaticAudioChannel channel = api.createStaticAudioChannel(UUID.randomUUID());
                channel.setCategory(CATEGORY);
                return channel::play;
            }

            @Override
            public boolean disabled() {
                return api.isDisabled();
            }
        });
    }
}
