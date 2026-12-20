package com.sneakyav.client.audio.voice;

import com.sneakyav.client.audio.MixerModel;
import com.sneakyav.client.audio.AudioModule;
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
                AudioModule.LOGGER.warn("This voice chat version has no {}: {}", name, e.toString());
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
                AudioModule.LOGGER.warn("Voice chat's {} failed, not used any more", name, e);
                handles = null;
                return otherwise;
            }
        }
    }

    /** One value of the client config: {@code read} is the accessor's getter for its type. */
    private record Setting(Method api, Method config, Method read) {
    }

    private record Mute(Method manager, Method get, Method set) {
    }

    private record Disable(Method manager, Method get, Method set, Method canEnable) {
    }

    /** An entry of voice chat's own config: the API's accessor can't change one. */
    private record Entry(Field config, Field entry, Method get, Method set, Method save) {
        Object of() throws ReflectiveOperationException {
            return entry.get(config.get(null));
        }
    }

    private record Players(Method manager, Method states, Method id, Method name, Method group, Field config,
                           Method get, Method set, Method save) {
    }

    private record Sounds(Method manager, Method categories, Method id, Field config, Method get, Method set,
                          Method save) {
    }

    /** What the sounds are called: apart from {@link Sounds}, so their volumes go on working without it. */
    private record Labels(Method search, Method display, Method description, Method displayDescription, String other) {
    }

    private record Range(Method client, Method connection, Method data, Method distance) {
    }

    private record Group(Method manager, Method group) {
    }

    private record Talking(Method client, Method cache, Method talking) {
    }

    private record Levels(Method client, Method cache, Method level) {
    }

    private final Part<Setting> setup;
    private final Part<Setting> devices;
    private final Map<Page, Part<Constructor<?>>> screens = new EnumMap<>(Page.class);
    private final Part<Mute> mute;
    private final Part<Disable> disable;
    private final Part<Entry> icons;
    private final Part<Players> players;
    private final Part<Sounds> sounds;
    private final Part<Labels> labels;
    private final Part<Range> range;
    private final Part<Group> group;
    private final Part<Talking> talking;
    private final Part<Levels> playerLevels, categoryLevels;
    private final Part<Setting> overall;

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
        setup = new Part<>("setup state", () -> setting(type, "getBoolean", boolean.class));
        devices = new Part<>("device names", () -> setting(type, "getString", String.class));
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
        icons = new Part<>("icon switch", () -> {
            Field hide = type.apply("config.ClientConfig").get().getField("hideIcons");
            return new Entry(voicechatClient.get().getField("CLIENT_CONFIG"), hide, hide.getType().getMethod("get"),
                    hide.getType().getMethod("set", Object.class), hide.getType().getMethod("save"));
        });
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
                    category.getMethod("getId"),
                    voicechatClient.get().getField("CATEGORY_VOLUME_CONFIG"),
                    volumeConfig.get().getMethod("getVolume", Object.class),
                    volumeConfig.get().getMethod("setVolume", Object.class, double.class, String[].class),
                    volumeConfig.get().getMethod("save"));
        });
        labels = new Part<>("sound names", () -> {
            Class<?> category = type.apply("plugins.impl.VolumeCategoryImpl").get();
            return new Labels(category.getMethod("getSearchName"), category.getMethod("getDisplayName"),
                    category.getMethod("getDescription"), category.getMethod("getDisplayDescription"),
                    (String) type.apply("config.CategoryVolumeConfig").get().getField("OTHER_CATEGORY").get(null));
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
        playerLevels = new Part<>("player sound levels", () -> levels(type, clientManager, clientVoicechat, "getPlayerAudioLevel", UUID.class));
        categoryLevels = new Part<>("category sound levels",
                () -> levels(type, clientManager, clientVoicechat, "getCategoryAudioLevel", String.class));
        overall = new Part<>("overall volume", () -> setting(type, "getDouble", double.class));
    }

    /** Voice chat's last level of one kind: {@code key} is what it keeps them by. */
    private static Levels levels(Function<String, Lookup<Class<?>>> type, Lookup<Class<?>> clientManager, Lookup<Class<?>> clientVoicechat,
            String getter, Class<?> key) throws ReflectiveOperationException {
        return new Levels(clientManager.get().getMethod("getClient"), clientVoicechat.get().getMethod("getTalkCache"),
                type.apply("voice.client.TalkCache").get().getMethod(getter, key));
    }

    private static Setting setting(Function<String, Lookup<Class<?>>> type, String getter, Class<?> value)
            throws ReflectiveOperationException {
        return new Setting(type.apply("plugins.impl.VoicechatClientApiImpl").get().getMethod("instance"),
                type.apply("api.VoicechatClientApi").get().getMethod("getClientConfig"),
                type.apply("api.config.ConfigAccessor").get().getMethod(getter, String.class, value));
    }

    private void lookUpScreen(Page page, Lookup<Class<?>> type, Class<?>... parameters) {
        screens.put(page, new Part<>(page.name().toLowerCase(java.util.Locale.ROOT) + " screen",
                () -> type.get().getConstructor(parameters)));
    }

    @Override
    public boolean setupFinished() {
        return setup.call(true, s -> (Boolean) s.read.invoke(s.config.invoke(s.api.invoke(null)), "onboarding_finished", false));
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
        return devices.call(null, s -> (String) s.read.invoke(s.config.invoke(s.api.invoke(null)), key, ""));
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
    public Boolean iconsHidden() {
        return icons.call(null, i -> (Boolean) i.get.invoke(i.of()));
    }

    @Override
    public void iconsHidden(boolean hidden) {
        icons.call(null, i -> {
            i.set.invoke(i.of(), hidden);
            return i.save.invoke(i.of());
        });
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
            Collection<?> categories = (Collection<?>) s.categories.invoke(s.manager.invoke(null));
            List<MixerModel.Sound> named = labels.call(null, l -> named(s, l, categories));
            if (named != null) return named;
            List<MixerModel.Sound> plain = new ArrayList<>();
            for (Object category : categories) {
                String id = (String) s.id.invoke(category);
                plain.add(new MixerModel.Sound(id, id, ""));
            }
            plain.sort(Comparator.comparing(MixerModel.Sound::id));
            return plain;
        });
    }

    private static List<MixerModel.Sound> named(Sounds s, Labels l, Collection<?> categories)
            throws ReflectiveOperationException {
        List<Object[]> found = new ArrayList<>();
        for (Object category : categories) {
            Object description = l.description.invoke(category) == null ? "" : ((Component) l.displayDescription.invoke(category)).getString();
            found.add(new Object[] {l.search.invoke(category), new MixerModel.Sound((String) s.id.invoke(category),
                    ((Component) l.display.invoke(category)).getString(), (String) description)});
        }
        found.sort(Comparator.comparing(f -> (String) f[0], String.CASE_INSENSITIVE_ORDER));
        List<MixerModel.Sound> all = new ArrayList<>();
        all.add(new MixerModel.Sound(l.other, "Everything else", "Sounds with no slider of their own"));
        found.forEach(f -> all.add((MixerModel.Sound) f[1]));
        return all;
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

    @Override
    public boolean playerLevels() {
        return playerLevels.works();
    }

    @Override
    public boolean categoryLevels() {
        return categoryLevels.works();
    }

    @Override
    public double playerLevel(UUID player) {
        return level(playerLevels, player);
    }

    @Override
    public double categoryLevel(String category) {
        return level(categoryLevels, category);
    }

    private static double level(Part<Levels> part, Object key) {
        return part.call(-127.0, l -> {
            Object client = l.client.invoke(null);
            return client == null ? -127.0 : (Double) l.level.invoke(l.cache.invoke(client), key);
        });
    }

    @Override
    public double overallVolume() {
        return overall.call(1.0, s -> (Double) s.read.invoke(s.config.invoke(s.api.invoke(null)), "voice_chat_volume", 1.0));
    }
}
