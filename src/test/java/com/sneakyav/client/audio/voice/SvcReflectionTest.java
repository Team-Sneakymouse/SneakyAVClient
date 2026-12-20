package com.sneakyav.client.audio.voice;

import com.sneakyav.client.audio.MixerModel;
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
        assertTrue(voice.setupFinished(), "unknown: the key is ours");
        assertNull(voice.speaker());
        assertNull(voice.muted());
        assertNull(voice.disabled());
        voice.disabled(false);
        assertNull(voice.iconsHidden());
        voice.iconsHidden(true);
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

    /** A voice chat whose client config has lost its text getter, and whose sounds have lost their names. */
    public static final class Api {
        public static Api instance() {
            return new Api();
        }

        public Flags getClientConfig() {
            return new Flags();
        }
    }

    public static final class Flags {
        public boolean getBoolean(String key, boolean otherwise) {
            return true;
        }
    }

    public static final class Client {
        public static final Volumes CATEGORY_VOLUME_CONFIG = new Volumes();

        public static Client getCategoryManager() {
            return new Client();
        }

        public List<Category> getCategories() {
            return List.of(new Category());
        }
    }

    public static final class Category {
        public String getId() {
            return "music";
        }
    }

    public static final class Volumes {
        public double getVolume(Object id) {
            return 0.5;
        }

        public void setVolume(Object id, double volume, String... comment) {
        }

        public void save() {
        }
    }

    @Test
    void aLostNameCostsNeitherTheSetupCheckNorTheVolumes() {
        SvcReflection voice = with(Map.of("plugins.impl.VoicechatClientApiImpl", Api.class,
                "api.VoicechatClientApi", Api.class, "api.config.ConfigAccessor", Flags.class,
                "voice.client.ClientManager", Client.class, "plugins.CategoryManager", Client.class,
                "plugins.impl.VolumeCategoryImpl", Category.class, "VoicechatClient", Client.class,
                "config.VolumeConfigBase", Volumes.class));
        assertTrue(voice.setupFinished());
        assertNull(voice.speaker());
        assertTrue(voice.soundsSupported());
        assertEquals(0.5, voice.categoryVolume("music"));
        assertEquals(List.of(new MixerModel.Sound("music", "music", "")), voice.sounds());
    }

    public static final class ConfigApi {
        private static Object config;

        public static ConfigApi instance() {
            return new ConfigApi();
        }

        public Object getClientConfig() {
            return config;
        }
    }

    public static final class Setup {
        private final boolean finished;

        Setup(boolean finished) {
            this.finished = finished;
        }

        public boolean getBoolean(String key, boolean otherwise) {
            return finished;
        }
    }

    @Test
    void theSetupIsUnfinishedOnlyWhenVoiceChatSaysSo() {
        Map<String, Class<?>> there = Map.of("plugins.impl.VoicechatClientApiImpl", ConfigApi.class,
                "api.VoicechatClientApi", ConfigApi.class, "api.config.ConfigAccessor", Setup.class);
        assertTrue(with(Map.of()).setupFinished(), "nothing to look it up in");

        ConfigApi.config = new Setup(false);
        assertFalse(with(there).setupFinished());
        ConfigApi.config = new Setup(true);
        assertTrue(with(there).setupFinished());
        ConfigApi.config = null; // the call on it fails
        assertTrue(with(there).setupFinished());
    }

    /** As voice chat's config entries are: the types a caller sees are interfaces, and setting gives the entry back. */
    public interface Entry<T> {
        T get();

        Entry<T> set(T value);

        Entry<T> save();
    }

    private static final class Hidden implements Entry<Boolean> {
        private boolean hidden, saved;

        @Override
        public Boolean get() {
            return hidden;
        }

        @Override
        public Entry<Boolean> set(Boolean value) {
            hidden = value;
            saved = false;
            return this;
        }

        @Override
        public Entry<Boolean> save() {
            saved = true;
            return this;
        }
    }

    public static final class Settings {
        public Entry<Boolean> hideIcons = new Hidden();
    }

    public static final class WithSettings {
        public static Settings CLIENT_CONFIG = new Settings();
    }

    @Test
    void theIconsAreHiddenAndShownAndThatIsSaved() {
        SvcReflection voice = with(Map.of("VoicechatClient", WithSettings.class, "config.ClientConfig", Settings.class));
        assertEquals(false, voice.iconsHidden());
        for (boolean hidden : new boolean[] {true, false}) {
            voice.iconsHidden(hidden);
            assertEquals(hidden, voice.iconsHidden());
            assertTrue(((Hidden) WithSettings.CLIENT_CONFIG.hideIcons).saved);
        }
    }
}
