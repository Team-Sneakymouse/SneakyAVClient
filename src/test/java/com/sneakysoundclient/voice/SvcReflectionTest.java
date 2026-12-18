package com.sneakysoundclient.voice;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SvcReflectionTest {

    public static final class Manager {
        private static final States STATES = new States();

        public static States getPlayerStateManager() {
            return STATES;
        }
    }

    /** Has the mute but not the sound switch, and its mute breaks when set. */
    public static final class States {
        public boolean isMuted() {
            return true;
        }

        public void setMuted(boolean muted) {
            throw new IllegalStateException("changed inside");
        }
    }

    public static final class Menu {
    }

    private static final String ROOT = "de.maxhenkel.voicechat.";

    private static SvcReflection with(Map<String, Class<?>> present) {
        Map<String, Class<?>> classes = new HashMap<>();
        present.forEach((name, type) -> classes.put(ROOT + name, type));
        return new SvcReflection(name -> {
            Class<?> type = classes.get(name);
            if (type == null) throw new ClassNotFoundException(name);
            return type;
        });
    }

    @Test
    void withNothingThereEverythingIsOffAndNothingThrows() {
        SvcReflection voice = with(Map.of());
        for (VoiceChat.Page page : VoiceChat.Page.values()) {
            assertFalse(voice.canOpen(page));
            assertNull(voice.screen(page, null));
        }
        assertFalse(voice.setupFinished(), "unknown: the key is left to voice chat");
        assertNull(voice.speaker());
        assertNull(voice.muted());
        assertNull(voice.disabled());
        voice.disabled(false);
        assertFalse(voice.playersSupported());
        assertFalse(voice.soundsSupported());
        assertEquals(List.of(), voice.players());
        assertEquals(List.of(), voice.categories());
        assertEquals(0, voice.range());
        assertNull(voice.ownGroup());
    }

    @Test
    void whatIsThereWorksAndOnlyWhatIsMissingOrThrowsIsOff() {
        SvcReflection voice = with(Map.of("voice.client.ClientManager", Manager.class,
                "voice.client.ClientPlayerStateManager", States.class, "gui.VoiceChatScreen", Menu.class));
        assertTrue(voice.canOpen(VoiceChat.Page.MENU));
        assertNotNull(voice.screen(VoiceChat.Page.MENU, null));
        assertFalse(voice.canOpen(VoiceChat.Page.SETTINGS));
        assertNull(voice.disabled());
        assertEquals(true, voice.muted());
        voice.muted(false);
        assertNull(voice.muted(), "greyed out once it has thrown");
        assertTrue(voice.canOpen(VoiceChat.Page.MENU));
    }
}
