package com.sneakysoundclient.voice;

import com.sneakysoundclient.MixerModel;
import com.sneakysoundclient.SneakySoundClient;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * {@link VoiceChat} by reflection into Simple Voice Chat's own classes (its API can't set volumes or open screens), so
 * a version that has changed costs only the parts that changed. Each part is looked up once, and switched off the
 * first time it fails. Checked against 2.6.28.
 */
public final class SvcReflection implements VoiceChat {

    private static final String ROOT = "de.maxhenkel.voicechat.";

    /** Looks a class up by name; throws if it isn't there. */
    interface Classes {
        Class<?> find(String name) throws ClassNotFoundException;
    }

    private interface Lookup<T> {
        T get() throws ReflectiveOperationException;
    }

    /** One thing that can be done: null parts mean this version doesn't have it. */
    private static final class Part<T> {
        private final String name;
        private T handles;

        Part(String name, Lookup<T> lookup) {
            this.name = name;
            try {
                handles = lookup.get();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                SneakySoundClient.LOGGER.warn("This voice chat version has no {}: {}", name, e.toString());
            }
        }

        boolean works() {
            return handles != null;
        }

        interface Use<T, R> {
            R with(T handles) throws Exception;
        }

        <R> R call(R otherwise, Use<T, R> use) {
            if (handles == null) return otherwise;
            try {
                return use.with(handles);
            } catch (Exception | LinkageError e) {
                SneakySoundClient.LOGGER.warn("Voice chat's {} failed, not used any more", name, e);
                handles = null;
                return otherwise;
            }
        }
    }

    private record Config(Method api, Method config, Method string, Method flag) {
    }

    private record Mute(Method manager, Method get, Method set) {
    }

    private record Disable(Method manager, Method get, Method set, Method canEnable) {
    }

    private record Players(Method manager, Method states, Method id, Method name, Method group, Field config,
                           Method get, Method set, Method save) {
    }

    private record Sounds(Method manager, Method categories, Method id, Method search, Method display,
                          Method description, Method displayDescription, String other, Field config,
                          Method get, Method set, Method save) {
    }

    private record Range(Method client, Method connection, Method data, Method distance) {
    }

    private record Group(Method manager, Method group) {
    }

    private record Talking(Method client, Method cache, Method talking) {
    }

    private final Part<Config> config;
    private final Map<Page, Part<Constructor<?>>> screens = new EnumMap<>(Page.class);
    private final Part<Mute> mute;
    private final Part<Disable> disable;
    private final Part<Players> players;
    private final Part<Sounds> sounds;
    private final Part<Range> range;
    private final Part<Group> group;
    private final Part<Talking> talking;

    public SvcReflection() {
        this(name -> Class.forName(name, false, SvcReflection.class.getClassLoader()));
    }

    SvcReflection(Classes classes) {
        Function<String, Lookup<Class<?>>> type = name -> () -> classes.find(ROOT + name);
        Lookup<Class<?>> clientManager = type.apply("voice.client.ClientManager");
        Lookup<Class<?>> stateManager = type.apply("voice.client.ClientPlayerStateManager");
        Lookup<Class<?>> clientVoicechat = type.apply("voice.client.ClientVoicechat");
        Lookup<Class<?>> voicechatClient = type.apply("VoicechatClient");
        Lookup<Class<?>> volumeConfig = type.apply("config.VolumeConfigBase");

        // The public API's client config, through its implementation: the API hands it to plugins only once voice chat
        // connects, and the menu key is pressed on servers without voice chat too
        config = new Part<>("client config", () -> {
            Method api = type.apply("plugins.impl.VoicechatClientApiImpl").get().getMethod("instance");
            Method get = type.apply("api.VoicechatClientApi").get().getMethod("getClientConfig");
            Class<?> accessor = type.apply("api.config.ConfigAccessor").get();
            return new Config(api, get, accessor.getMethod("getString", String.class, String.class),
                    accessor.getMethod("getBoolean", String.class, boolean.class));
        });
        lookUpScreen(Page.SPEAKER, type.apply("gui.audiodevice.SelectSpeakerScreen"), Screen.class);
        lookUpScreen(Page.MICROPHONE, type.apply("gui.audiodevice.SelectMicrophoneScreen"), Screen.class);
        lookUpScreen(Page.SETTINGS, type.apply("gui.VoiceChatSettingsScreen"), Screen.class);
        lookUpScreen(Page.MENU, type.apply("gui.VoiceChatScreen"));
        lookUpScreen(Page.VOLUMES, type.apply("gui.volume.AdjustVolumesScreen"));
        mute = new Part<>("microphone mute", () -> new Mute(clientManager.get().getMethod("getPlayerStateManager"),
                stateManager.get().getMethod("isMuted"), stateManager.get().getMethod("setMuted", boolean.class)));
        disable = new Part<>("sound switch", () -> new Disable(clientManager.get().getMethod("getPlayerStateManager"),
                stateManager.get().getMethod("isDisabled"), stateManager.get().getMethod("setDisabled", boolean.class),
                stateManager.get().getMethod("canEnable")));
        players = new Part<>("player volumes", () -> {
            Class<?> state = type.apply("voice.common.PlayerState").get();
            return new Players(clientManager.get().getMethod("getPlayerStateManager"),
                    stateManager.get().getMethod("getPlayerStates", boolean.class),
                    state.getMethod("getUuid"), state.getMethod("getName"), state.getMethod("getGroup"),
                    voicechatClient.get().getField("PLAYER_VOLUME_CONFIG"),
                    volumeConfig.get().getMethod("getVolume", Object.class),
                    volumeConfig.get().getMethod("setVolume", Object.class, double.class, String[].class),
                    volumeConfig.get().getMethod("save"));
        });
        sounds = new Part<>("sound volumes", () -> {
            Class<?> category = type.apply("plugins.impl.VolumeCategoryImpl").get();
            return new Sounds(clientManager.get().getMethod("getCategoryManager"),
                    type.apply("plugins.CategoryManager").get().getMethod("getCategories"),
                    category.getMethod("getId"), category.getMethod("getSearchName"), category.getMethod("getDisplayName"),
                    category.getMethod("getDescription"), category.getMethod("getDisplayDescription"),
                    (String) type.apply("config.CategoryVolumeConfig").get().getField("OTHER_CATEGORY").get(null),
                    voicechatClient.get().getField("CATEGORY_VOLUME_CONFIG"),
                    volumeConfig.get().getMethod("getVolume", Object.class),
                    volumeConfig.get().getMethod("setVolume", Object.class, double.class, String[].class),
                    volumeConfig.get().getMethod("save"));
        });
        range = new Part<>("voice distance", () -> new Range(clientManager.get().getMethod("getClient"),
                clientVoicechat.get().getMethod("getConnection"),
                type.apply("voice.client.ClientVoicechatConnection").get().getMethod("getData"),
                type.apply("voice.client.InitializationData").get().getMethod("getVoiceChatDistance")));
        group = new Part<>("own group", () -> new Group(clientManager.get().getMethod("getPlayerStateManager"),
                stateManager.get().getMethod("getGroupID")));
        talking = new Part<>("talking state", () -> new Talking(clientManager.get().getMethod("getClient"),
                clientVoicechat.get().getMethod("getTalkCache"),
                type.apply("voice.client.TalkCache").get().getMethod("isTalking", UUID.class)));
    }

    private void lookUpScreen(Page page, Lookup<Class<?>> type, Class<?>... parameters) {
        screens.put(page, new Part<>(page.name().toLowerCase(java.util.Locale.ROOT) + " screen",
                () -> type.get().getConstructor(parameters)));
    }

    @Override
    public boolean setupFinished() {
        return config.call(false, c -> (Boolean) c.flag.invoke(c.config.invoke(c.api.invoke(null)), "onboarding_finished", false));
    }

    @Override
    public String speaker() {
        return setting("speaker");
    }

    @Override
    public String microphone() {
        return setting("microphone");
    }

    private String setting(String key) {
        return config.call(null, c -> (String) c.string.invoke(c.config.invoke(c.api.invoke(null)), key, ""));
    }

    @Override
    public boolean canOpen(Page page) {
        return screens.get(page).works();
    }

    @Override
    public Object screen(Page page, Object parent) {
        return screens.get(page).call(null, constructor -> constructor.getParameterCount() == 0
                ? constructor.newInstance() : constructor.newInstance(parent));
    }

    @Override
    public boolean isOwnScreen(Object screen) {
        return screen != null && screen.getClass().getName().startsWith(ROOT);
    }

    @Override
    public Boolean muted() {
        return mute.call(null, m -> (Boolean) m.get.invoke(m.manager.invoke(null)));
    }

    @Override
    public void muted(boolean muted) {
        mute.call(null, m -> m.set.invoke(m.manager.invoke(null), muted));
    }

    @Override
    public Boolean disabled() {
        return disable.call(null, d -> (Boolean) d.get.invoke(d.manager.invoke(null)));
    }

    @Override
    public boolean canEnable() {
        return disable.call(false, d -> (Boolean) d.canEnable.invoke(d.manager.invoke(null)));
    }

    @Override
    public void disabled(boolean disabled) {
        if (!disabled && !canEnable()) return;
        disable.call(null, d -> d.set.invoke(d.manager.invoke(null), disabled));
    }

    @Override
    public boolean playersSupported() {
        return players.works();
    }

    @Override
    public List<Account> players() {
        return players.call(List.of(), p -> {
            List<Account> accounts = new ArrayList<>();
            for (Object state : (Collection<?>) p.states.invoke(p.manager.invoke(null), false)) {
                accounts.add(new Account((UUID) p.id.invoke(state), (String) p.name.invoke(state), (UUID) p.group.invoke(state)));
            }
            return accounts;
        });
    }

    @Override
    public double playerVolume(UUID player) {
        return players.call(1.0, p -> (Double) p.get.invoke(p.config.get(null), player));
    }

    @Override
    public void playerVolume(UUID player, String name, double volume) {
        players.call(null, p -> p.set.invoke(p.config.get(null), player, volume, new String[] {"Volume of " + name}));
    }

    @Override
    public void savePlayers() {
        players.call(null, p -> p.save.invoke(p.config.get(null)));
    }

    @Override
    public boolean soundsSupported() {
        return sounds.works();
    }

    @Override
    public List<MixerModel.Sound> sounds() {
        return sounds.call(List.of(), s -> {
            List<Object[]> found = new ArrayList<>();
            for (Object category : (Collection<?>) s.categories.invoke(s.manager.invoke(null))) {
                Object description = s.description.invoke(category) == null ? "" : ((Component) s.displayDescription.invoke(category)).getString();
                found.add(new Object[] {s.search.invoke(category), new MixerModel.Sound((String) s.id.invoke(category),
                        ((Component) s.display.invoke(category)).getString(), (String) description)});
            }
            found.sort(Comparator.comparing(f -> (String) f[0], String.CASE_INSENSITIVE_ORDER));
            List<MixerModel.Sound> all = new ArrayList<>();
            all.add(new MixerModel.Sound(s.other, "Everything else", "Sounds with no slider of their own"));
            found.forEach(f -> all.add((MixerModel.Sound) f[1]));
            return all;
        });
    }

    @Override
    public List<String> categories() {
        return sounds.call(List.of(), s -> {
            List<String> ids = new ArrayList<>();
            for (Object category : (Collection<?>) s.categories.invoke(s.manager.invoke(null))) ids.add((String) s.id.invoke(category));
            return ids;
        });
    }

    @Override
    public double categoryVolume(String category) {
        return sounds.call(1.0, s -> (Double) s.get.invoke(s.config.get(null), category));
    }

    @Override
    public void categoryVolume(String category, double volume) {
        sounds.call(null, s -> s.set.invoke(s.config.get(null), category, volume, new String[0]));
    }

    @Override
    public void saveCategories() {
        sounds.call(null, s -> s.save.invoke(s.config.get(null)));
    }

    @Override
    public double range() {
        return range.call(0.0, r -> {
            Object client = r.client.invoke(null);
            Object connection = client == null ? null : r.connection.invoke(client);
            Object data = connection == null ? null : r.data.invoke(connection);
            return data == null ? 0.0 : (Double) r.distance.invoke(data);
        });
    }

    @Override
    public UUID ownGroup() {
        return group.call(null, g -> (UUID) g.group.invoke(g.manager.invoke(null)));
    }

    @Override
    public boolean talking(UUID player) {
        return talking.call(false, t -> {
            Object client = t.client.invoke(null);
            return client != null && (Boolean) t.talking.invoke(t.cache.invoke(client), player);
        });
    }
}
