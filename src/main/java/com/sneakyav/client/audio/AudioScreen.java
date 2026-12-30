package com.sneakyav.client.audio;

import com.sneakyav.client.audio.voice.PlayerVolumes;
import com.sneakyav.client.audio.voice.SoundVolumes;
import com.sneakyav.client.audio.voice.VoiceChat;
import com.sneakyav.client.relief.ItemTextures;
import com.sneakyav.client.voice.VoiceClient;
import com.sneakyav.client.voice.VoiceScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractScrollArea;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ScrollableLayout;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.layouts.LayoutSettings;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The audio menu: voice chat's devices and switches, the volumes of players and of server sounds, and this mod's songs.
 * What only voice chat can change opens its own screens. Vanilla widgets, scrolling where they don't fit; the list of
 * the two volume tabs is {@link MixerView}.
 */
final class AudioScreen extends Screen {

    private enum Tab {
        SETTINGS("Settings"), PLAYERS("Players"), SOUNDS("Server sounds"), SONGS("Songs");

        private final String title;

        Tab(String title) {
            this.title = title;
        }
    }

    private static final int DIM = 0xFFA0A0A0, TRACK = 0xFF202020, FILL = 0xFF3C8F4A, USAGE_TICKS = 40, MAX_LATENCY = 500, DEFAULT_LATENCY = 160;
    private static final String NEEDS_VOICE_CHAT = "Needs Simple Voice Chat";
    private static final String NEEDS_SERVER = "Join a server first";
    private static final String UNSUPPORTED = "This voice chat version doesn't support it";

    /** The system's folder dialog, or null where the game has none (26.3 on): folders are dropped on the window then. */
    private static final Method FOLDER_DIALOG = folderDialog();

    /** Set going by the buttons for voice chat's screens; the client tick asks it when to come back. */
    private static final MenuReturn RETURN = new MenuReturn();

    /** What the menu went back to when it was left for one of voice chat's screens. */
    private static Screen returnTo;
    /** This menu was closed, maybe only for one of the screens it opens. */
    private static boolean left;

    // Kept for the session
    private static Tab shown = Tab.SETTINGS;
    /** Whose players the menu was built for, or null. */
    private PlayerVolumes people;
    private static boolean choosingFolder;
    private static String folderProblem = "";

    /** Run every tick: widgets that show what may change under them. */
    private final List<Runnable> refresh = new ArrayList<>();
    /** The scrolling part of the Audio and Songs tabs. */
    private AbstractScrollArea scrolling;
    /** How wide its rows are. */
    private int rowWidth;
    private MixerView mixer;
    private EditBox search;
    private String searched = "";
    private CompletableFuture<FileCache.Usage> usage;
    private FileCache.Usage lastUsage;
    private CompletableFuture<FileCache.Cleared> cleared;
    private int ticks;
    /** Shown when this one closes; null in the game. */
    private final Screen parent;

    AudioScreen(Screen parent) {
        super(Component.literal("Audio"));
        this.parent = parent;
    }

    /** Every tick: back here from one of voice chat's screens that this menu opened, and what waits for the menu to be left. */
    static void tick(Minecraft minecraft, boolean theirs) {
        Screen now = minecraft.gui.screen();
        if (RETURN.closed(now instanceof TitleScreen ? null : now, theirs) && (minecraft.player != null || returnTo != null)) {
            minecraft.gui.setScreen(new AudioScreen(returnTo));
            returnTo = null;
        } else if (now instanceof AudioScreen) {
            returnTo = null;
        } else if (left && !theirs && !(now instanceof VoiceScreen || now instanceof KeyBindsScreen || now instanceof ConfirmScreen)) {
            left = false;
            ItemTextures.apply();
        }
    }

    /** The connection ended or a new one began. */
    static void forget() {
        RETURN.forget();
        returnTo = null;
    }

    @Override
    protected void init() {
        released(); // rebuilt under a drag, say by a window resize: that drag gets no release
        people = PlayerVolumes.current();
        Meters.watched = true;
        double scrolled = scrolling == null ? 0 : scrolling.scrollAmount();
        refresh.clear();
        scrolling = null;
        mixer = null;
        int panel = Math.min(width - 8, 340);
        int tab = (panel - 6) / 4;
        int x = (width - panel) / 2;
        for (Tab each : Tab.values()) {
            Button button = addRenderableWidget(Button.builder(Component.literal(each.title), b -> show(each))
                    .bounds(x + each.ordinal() * (tab + 2), 6, tab, 20).build());
            button.active = each != shown;
        }
        if (shown == Tab.PLAYERS || shown == Tab.SOUNDS) {
            volumes(shown == Tab.PLAYERS);
        } else {
            // behind everything else: the volume tabs' panel, so text reads over a bright sky
            addRenderableWidget(new Canvas(x, 28, panel, height - 56,
                    graphics -> graphics.fill(x, 28, x + panel, height - 28, MixerView.PANEL)));
            rowWidth = Math.min(width - 30, 310);
            LinearLayout rows = LinearLayout.vertical().spacing(4);
            if (shown == Tab.SETTINGS) audio(rows);
            else songs(rows);
            refresh.forEach(Runnable::run);
            scrollable(rows, scrolled);
        }
        refresh.forEach(Runnable::run);
        addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose()).bounds(width / 2 - 100, height - 24, 200, 20).build());
    }

    private void show(Tab tab) {
        released();
        Config.saveKaraokeLatency(); // set with the arrow keys, there was no release
        shown = tab;
        scrolling = null;
        rebuildWidgets();
    }

    private void scrollable(LinearLayout rows, double scrolled) {
        ScrollableLayout layout = new ScrollableLayout(minecraft, rows, height - 58);
        layout.arrangeElements();
        layout.setX((width - layout.getWidth()) / 2);
        layout.setY(30);
        layout.visitWidgets(widget -> {
            addRenderableWidget(widget);
            if (widget instanceof AbstractScrollArea area) scrolling = area;
        });
        if (scrolling != null) scrolling.setScrollAmount(scrolled);
    }

    /** A widget on a row of its own, as wide as the rows are. */
    private <T extends AbstractWidget> T wide(LinearLayout rows, T widget) {
        widget.setWidth(rowWidth);
        return rows.addChild(widget);
    }

    private static void beside(LinearLayout rows, LayoutElement left, LayoutElement right) {
        LinearLayout row = LinearLayout.horizontal().spacing(4);
        row.addChild(left, LayoutSettings::alignVerticallyMiddle);
        row.addChild(right, LayoutSettings::alignVerticallyMiddle);
        rows.addChild(row);
    }

    /** A line of text, read every tick; one too long for {@code width} scrolls. */
    private StringWidget line(int width, Supplier<String> text) {
        StringWidget line = new StringWidget(Component.literal(text.get()), font).setMaxWidth(width, StringWidget.TextOverflow.SCROLLING);
        refresh.add(() -> line.setMessage(Component.literal(text.get())));
        return line;
    }

    private static String qualityLabel() {
        return "Maximum video quality: " + VideoLimit.label(Config.maxVideoLines);
    }

    private static String texturesLabel() {
        return "Item textures: " + ItemTextures.size.label();
    }

    private static String creaturesLabel() {
        return "Download creatures: " + (Config.creatures ? "On" : "Off");
    }

    private static Button button(String label, Runnable press) {
        return Button.builder(Component.literal(label), b -> press.run()).build();
    }

    /** Greys a widget out, saying why, or with a null reason turns it back on. */
    private static Runnable greyed(AbstractWidget widget, Supplier<String> reason) {
        String[] said = {null};
        return () -> {
            String why = reason.get();
            widget.active = why == null;
            if (!Objects.equals(why, said[0])) widget.setTooltip(why == null ? null : Tooltip.create(Component.literal(why)));
            said[0] = why;
        };
    }

    // ---- Audio

    private void audio(LinearLayout rows) {
        VoiceChat voice = VoiceChat.get();
        if (VoiceClient.get().connected()) { // our own voice chat: its controls, and none of Simple Voice Chat's beside them
            VoiceClient own = VoiceClient.get();
            Button mine = button("Your microphone", () -> own.microphoneOn(!own.microphoneOn()));
            Button all = button("All voices", () -> own.deafened(!own.deafened()));
            refresh.add(() -> {
                mine.setMessage(Component.literal("Your microphone: " + (own.microphoneOn() ? "on" : own.newHere() ? "off on this server" : "muted")));
                all.setMessage(Component.literal("All voices: " + (own.deafened() ? "muted" : "on")));
            });
            wide(rows, mine);
            wide(rows, all);
            wide(rows, button("Voice settings and microphone test...", () -> minecraft.gui.setScreen(new VoiceScreen(this))));
            general(rows);
            return;
        }
        if (Config.hasVoice && (voice == null || minecraft.level == null)) { // before joining, nobody knows which one the server has
            Button own = button(voice == null ? "Voice settings and microphone test..." : "SneakyAV voice settings and microphone test...",
                    () -> minecraft.gui.setScreen(new VoiceScreen(this)));
            if (voice != null) own.setTooltip(Tooltip.create(Component.literal("For servers with SneakyAV's voice chat. The rows below are Simple Voice Chat's.")));
            wide(rows, own);
        }
        if (Config.hasVoice && voice == null) {
            general(rows);
            return;
        }
        wide(rows, device("Speaker", voice, VoiceChat.Page.SPEAKER));
        wide(rows, device("Microphone", voice, VoiceChat.Page.MICROPHONE));

        Button microphone = button("Your microphone", () -> {
            Boolean muted = voice.muted();
            if (muted != null) voice.muted(!muted);
        });
        Runnable microphoneGrey = greyed(microphone, () -> voice == null ? NEEDS_VOICE_CHAT : voice.muted() == null ? UNSUPPORTED : null);
        refresh.add(() -> {
            Boolean muted = voice == null ? null : voice.muted();
            microphone.setMessage(Component.literal("Your microphone" + (muted == null ? "" : muted ? ": muted" : ": on")));
            microphoneGrey.run();
        });
        wide(rows, microphone);

        Button sound = button("All sound", () -> {
            Boolean disabled = voice.disabled();
            if (disabled != null) voice.disabled(!disabled);
        });
        Runnable soundGrey = greyed(sound, () -> {
            if (voice == null) return NEEDS_VOICE_CHAT;
            Boolean disabled = voice.disabled();
            if (disabled == null) return UNSUPPORTED;
            return disabled && !voice.canEnable() ? "Voice chat can't be turned on right now" : null;
        });
        refresh.add(() -> {
            Boolean disabled = voice == null ? null : voice.disabled();
            sound.setMessage(Component.literal("All sound" + (disabled == null ? "" : disabled ? ": muted" : ": on")));
            soundGrey.run();
        });
        wide(rows, sound);

        Button icons = button("Voice chat icons", () -> {
            Boolean hidden = voice.iconsHidden();
            if (hidden != null) voice.iconsHidden(!hidden);
        });
        icons.setTooltip(Tooltip.create(Component.literal("Voice chat's icons on your screen and over players. Voice chat has a key for this too: see \"Change keys...\"")));
        Runnable iconsGrey = greyed(icons, () -> voice == null ? NEEDS_VOICE_CHAT : voice.iconsHidden() == null ? UNSUPPORTED : null);
        refresh.add(() -> {
            Boolean hidden = voice == null ? null : voice.iconsHidden();
            icons.setMessage(Component.literal("Voice chat icons" + (hidden == null ? "" : hidden ? ": hidden" : ": showing")));
            iconsGrey.run();
        });
        wide(rows, icons);

        Button settings = page("Voice chat settings...", voice, VoiceChat.Page.SETTINGS);
        Button menu = page("Voice chat menu...", voice, VoiceChat.Page.MENU);
        settings.setWidth((rowWidth - 4) / 2);
        menu.setWidth((rowWidth - 4) / 2);
        beside(rows, settings, menu);
        general(rows);
    }

    private void general(LinearLayout rows) {
        wide(rows, button("Change keys...", () -> minecraft.gui.setScreen(new KeyBindsScreen(this, minecraft.options))));
        Button quality = Button.builder(Component.literal(qualityLabel()), b -> {
            Config.maxVideoLines(VideoLimit.next(Config.maxVideoLines));
            b.setMessage(Component.literal(qualityLabel()));
        }).tooltip(Tooltip.create(Component.literal(
                "The sharpest video screens send you. Lower it if TVs stutter on your connection. Very large screens can't go below a quarter of their size."))).build();
        wide(rows, quality);
        Button textures = Button.builder(Component.literal(texturesLabel()), b -> {
            Config.itemTextures(ItemTextures.size.next());
            b.setMessage(Component.literal(texturesLabel()));
        }).tooltip(Tooltip.create(Component.literal(
                "For computers short of graphics memory. Many item textures lose half their detail. With Smallest, some small text on items and menus gets hard to read, and creatures, vehicles and other models look rougher, with some wrong colors. The packs load again when you close this menu."))).build();
        wide(rows, textures);
        Button creatures = Button.builder(Component.literal(creaturesLabel()), b -> {
            Config.creatures(!Config.creatures);
            b.setMessage(Component.literal(creaturesLabel()));
        }).tooltip(Tooltip.create(Component.literal(
                "On: creatures and other animated models are downloaded once and your computer moves them, which needs far less internet. Turn it off if one looks wrong. The server then sends their movements as before."))).build();
        if (Config.hasCreatures) wide(rows, creatures);
    }

    /** A button for one of voice chat's screens. */
    private Button page(String label, VoiceChat voice, VoiceChat.Page page) {
        return opens(button(label, () -> open(voice, page)), voice, page);
    }

    private void open(VoiceChat voice, VoiceChat.Page page) {
        if (voice.screen(page, this) instanceof Screen screen) {
            RETURN.opened();
            returnTo = parent;
            minecraft.gui.setScreen(screen);
        }
    }

    private Button opens(Button button, VoiceChat voice, VoiceChat.Page page) {
        refresh.add(greyed(button, () -> voice == null ? NEEDS_VOICE_CHAT : !voice.canOpen(page) ? UNSUPPORTED
                : minecraft.level == null && (page == VoiceChat.Page.MENU || page == VoiceChat.Page.VOLUMES) ? NEEDS_SERVER : null));
        return button;
    }

    /** The device in use, behind an icon of what it is, with both in words when pointed at. */
    private Button device(String title, VoiceChat voice, VoiceChat.Page page) {
        boolean speaker = page == VoiceChat.Page.SPEAKER;
        String device = voice == null ? null : speaker ? voice.speaker() : voice.microphone();
        String name = device == null ? null : deviceName(device);
        Button button = new IconButton(speaker ? IconButton.SPEAKER : IconButton.MICROPHONE, title,
            Component.literal(name == null ? title : name), () -> open(voice, page));
        if (name != null) button.setTooltip(Tooltip.create(Component.literal(title + ": " + name)));
        return opens(button, voice, page);
    }

    /** A sound device as Windows or the system calls it: OpenAL puts "OpenAL Soft on " before every one. */
    static String deviceName(String name) {
        return name.isEmpty() ? "System default" : name.replaceFirst("^OpenAL Soft on (?=.)", "");
    }

    // ---- Players and Server sounds

    private void volumes(boolean players) {
        VoiceChat voice = VoiceChat.get();
        SoundVolumes sounds = SoundVolumes.current();
        if (minecraft.level == null) {
            middle(players ? "The players of a server are here once you join it" : "The sounds of a server are here once you join it");
            return;
        }
        if (players ? people == null : sounds == null) {
            middle(Config.hasVoice ? "This server has no voice chat that you can use" : NEEDS_VOICE_CHAT);
            return;
        }
        if (!(players ? people.playersSupported() : sounds.soundsSupported())) {
            middle(UNSUPPORTED);
            Button own = page("Open voice chat volumes", voice, VoiceChat.Page.VOLUMES);
            own.setRectangle(200, 20, width / 2 - 100, height / 2);
            addRenderableWidget(own);
            return;
        }
        int panel = Math.min(width - 20, MixerView.WIDEST);
        int toggle = 86;
        search = new EditBox(font, (width - panel) / 2, 30, panel - toggle - 4, 18, Component.literal("Search"));
        Button heard = Button.builder(Component.literal(heardLabel()), b -> {
            MixerView.heardOnly = !MixerView.heardOnly;
            b.setMessage(Component.literal(heardLabel()));
        }).bounds((width + panel) / 2 - toggle, 29, toggle, 20).tooltip(Tooltip.create(Component.literal(
                "List only what there is sound from"))).build();
        addRenderableWidget(heard);
        refresh.add(() -> {
            heard.active = MixerView.canFilter(players ? people : null, sounds);
            heard.setMessage(Component.literal(heard.active ? heardLabel() : "Heard now: off"));
        });
        search.setHint(Component.literal("Search").withStyle(style -> style.withColor(DIM)));
        search.setMaxLength(32);
        search.setValue(searched);
        search.setResponder(text -> searched = text);
        addRenderableWidget(search);
        setInitialFocus(search);
        MixerView view = new MixerView(players ? people : null, sounds, width, 52, height - 40);
        mixer = view;
        addRenderableWidget(new Canvas(0, 52, width, height - 76, graphics -> {
            view.filter(searched);
            view.render(graphics, (int) minecraft.mouseHandler.getScaledXPos(minecraft.getWindow()),
                    (int) minecraft.mouseHandler.getScaledYPos(minecraft.getWindow()));
        }));
    }

    private static String heardLabel() {
        return "Heard now: " + (MixerView.heardOnly ? "on" : "off");
    }

    private void middle(String text) {
        StringWidget line = new StringWidget(Component.literal(text).withStyle(style -> style.withColor(DIM)), font);
        line.setPosition((width - line.getWidth()) / 2, height / 2 - 16);
        addRenderableWidget(line);
    }

    // ---- Songs

    private void songs(LinearLayout rows) {
        usage = AudioModule.cache.usage();
        rows.addChild(line(rowWidth, () -> "Server sound plugin: " + (AudioModule.connected() ? "connected" : "not connected")));
        rows.addChild(line(rowWidth, () -> "Sounds play through: " + playsThrough()[0]));
        rows.addChild(line(rowWidth, () -> playsThrough()[1]));
        rows.addChild(line(rowWidth, () -> {
            FileCache.Downloads now = AudioModule.cache.downloads();
            if (now.count() == 0) return "Nothing is downloading";
            return "Downloading " + now.count() + ": " + megabytes(now.done()) + " of " + megabytes(now.total()) + " MB";
        }));
        rows.addChild(progress(rowWidth));
        rows.addChild(line(rowWidth, this::saved));
        wide(rows, button("Delete saved songs", () -> minecraft.gui.setScreen(new ConfirmScreen(yes -> {
            if (yes) cleared = AudioModule.cache.clear();
            minecraft.gui.setScreen(this);
        }, Component.literal("Delete saved songs?"), Component.literal("They're downloaded again when the server next plays them.")))));
        if (cleared != null) {
            rows.addChild(line(rowWidth, this::deleted));
            rows.addChild(line(rowWidth, this::kept));
            rows.addChild(line(rowWidth, () -> finished() ? cleared.join().hint() : ""));
        }

        LatencySlider delay = new LatencySlider(rowWidth - 94);
        Button reset = button("Reset to " + DEFAULT_LATENCY, delay::reset);
        reset.setWidth(90);
        beside(rows, delay, reset);

        rows.addChild(line(rowWidth, () -> "Music folders (songs there aren't downloaded):"));
        for (Path folder : Config.musicFolders) {
            Button remove = button("Remove", () -> changeFolders(lines -> MusicFolders.without(lines, folder)));
            remove.setWidth(60);
            String fitted = MusicFolders.shortened(folder.toString(), folder.getFileSystem().getSeparator(),
                    text -> font.width(text) <= rowWidth - 64);
            StringWidget path = line(rowWidth - 64, () -> fitted);
            path.setTooltip(Tooltip.create(Component.literal(folder.toString())));
            beside(rows, remove, path);
        }
        Button add = button("Add a folder...", AudioScreen::chooseFolder);
        refresh.add(greyed(add, () -> FOLDER_DIALOG == null ? "Drag a folder onto this window to add it" : null));
        refresh.add(() -> add.active = FOLDER_DIALOG != null && !choosingFolder);
        wide(rows, add);
        if (FOLDER_DIALOG == null) rows.addChild(line(rowWidth, () -> "Drag a folder onto this window to add it"));
        if (!folderProblem.isEmpty()) rows.addChild(line(rowWidth, () -> folderProblem));
    }

    /** A bar for the downloads in progress, not there when there are none. */
    private static Canvas progress(int width) {
        Canvas[] bar = new Canvas[1];
        bar[0] = new Canvas(0, 0, width, 4, graphics -> {
            FileCache.Downloads now = AudioModule.cache.downloads();
            if (now.total() <= 0) return;
            int x = bar[0].getX(), y = bar[0].getY();
            graphics.fill(x, y, x + width, y + 4, TRACK);
            graphics.fill(x, y, x + (int) (width * Math.min(1.0, (double) now.done() / now.total())), y + 4, FILL);
        });
        return bar[0];
    }

    /** What plays the server's sounds now, and on a second line why not this mod. */
    private static String[] playsThrough() {
        boolean own = VoiceClient.get().connected();
        if (!AudioModule.connected()) return new String[] {"nothing right now", ""};
        if (!own && VoiceChat.get() == null) return new String[] {"nothing", "Simple Voice Chat isn't installed"};
        VoiceOutput output = VoiceOutput.get();
        String silent = output == null ? "voice chat is not connected" : output.notReady();
        if (silent != null) return new String[] {"nothing", silent};
        String why = AudioModule.VOICES_ENGINE.notReady();
        return why == null ? new String[] {"This mod", ""} : new String[] {own ? "This mod, as they arrive" : "Simple Voice Chat", (own ? "Not from saved songs: " : "Not this mod: ") + why};
    }

    private String saved() {
        if (usage.isDone() && !usage.isCompletedExceptionally()) lastUsage = usage.join();
        if (usage.isCompletedExceptionally()) return "Saved songs: couldn't read the cache folder";
        if (lastUsage == null) return "Saved songs: looking...";
        return "Saved songs: " + lastUsage.files() + ", " + megabytes(lastUsage.bytes()) + " of " + (lastUsage.limit() >> 20) + " MB";
    }

    private String deleted() {
        if (!cleared.isDone()) return "Deleting...";
        if (cleared.isCompletedExceptionally()) return "Couldn't delete: the cache folder can't be read";
        return "Deleted " + cleared.join().removed();
    }

    private String kept() {
        return finished() ? cleared.join().kept() : "";
    }

    private boolean finished() {
        return cleared.isDone() && !cleared.isCompletedExceptionally();
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / 1048576.0);
    }

    /** 0 to 500 ms in steps of 10. A value typed into the file is shown as it is until the slider is moved. */
    private static final class LatencySlider extends AbstractSliderButton {
        private LatencySlider(int width) {
            super(0, 0, width, 20, Component.empty(), Math.clamp((double) Config.karaokeLatencyMs / MAX_LATENCY, 0, 1));
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal("Headphone delay: " + Config.karaokeLatencyMs + " ms"));
        }

        @Override
        protected void applyValue() {
            int ms = (int) Math.round(value * MAX_LATENCY / 10) * 10;
            if (ms != Config.karaokeLatencyMs) Config.karaokeLatency(ms);
        }

        @Override
        public void onRelease(MouseButtonEvent event) {
            super.onRelease(event);
            Config.saveKaraokeLatency();
        }

        private void reset() {
            Config.karaokeLatency(DEFAULT_LATENCY);
            Config.saveKaraokeLatency();
            value = (double) DEFAULT_LATENCY / MAX_LATENCY;
            updateMessage();
        }
    }

    private static void changeFolders(UnaryOperator<List<String>> change) {
        try {
            Config.changeMusicFolders(change);
            folderProblem = "";
        } catch (IOException e) {
            AudioModule.LOGGER.warn("Could not change the music folders: {}", e.toString());
            folderProblem = "Couldn't save the folder list";
        }
        if (Minecraft.getInstance().gui.screen() instanceof AudioScreen screen) screen.rebuildWidgets();
    }

    private static Method folderDialog() {
        try {
            return Class.forName("org.lwjgl.util.tinyfd.TinyFileDialogs")
                    .getMethod("tinyfd_selectFolderDialog", CharSequence.class, CharSequence.class);
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    /** The system's folder dialog, which blocks: on a thread of its own, one at a time. */
    private static void chooseFolder() {
        if (choosingFolder) return;
        choosingFolder = true;
        Thread dialog = new Thread(() -> {
            String chosen = null;
            try {
                chosen = (String) FOLDER_DIALOG.invoke(null, "Choose a music folder", "");
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                AudioModule.LOGGER.warn("No folder dialog: {}", e.toString());
            }
            String folder = chosen;
            Minecraft.getInstance().execute(() -> {
                choosingFolder = false;
                if (folder == null || folder.isBlank()) return;
                try {
                    addFolder(Path.of(folder));
                } catch (InvalidPathException e) {
                    AudioModule.LOGGER.warn("Music folder '{}' isn't a possible path", folder);
                }
            });
        }, "SneakyAVClient folder dialog");
        dialog.setDaemon(true);
        dialog.start();
    }

    private static void addFolder(Path folder) {
        changeFolders(lines -> MusicFolders.with(lines, folder));
    }

    @Override
    public void onFilesDrop(List<Path> dropped) {
        if (shown != Tab.SONGS) return;
        dropped.stream().filter(Files::isDirectory).forEach(AudioScreen::addFolder);
    }

    // ---- the screen

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return parent != null && parent.isPauseScreen();
    }

    @Override
    public void tick() {
        voiceChanged();
        refresh.forEach(Runnable::run);
        MenuLevels.poll(PlayerVolumes.current(), SoundVolumes.current());
        Meters.LIVE.tick(System.nanoTime());
        if (shown == Tab.SONGS && ++ticks % USAGE_TICKS == 0 && usage.isDone()) usage = AudioModule.cache.usage();
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (voiceChanged()) return true;
        return super.mouseClicked(event, doubleClick) || mixer != null && mixer.clicked(event);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (voiceChanged()) return true;
        return mixer != null && mixer.dragged(event) || super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        return released() || super.mouseReleased(event);
    }

    /**
     * Our voice chat came or went while the menu is open: everything on it is built again for the one in use now, so nothing on
     * it changes the other's volumes. What was changed in that one is kept.
     */
    private boolean voiceChanged() {
        if (people == PlayerVolumes.current()) return false;
        if (people != null && shown == Tab.PLAYERS) people.savePlayers();
        mixer = null; // a drag ends here
        rebuildWidgets();
        return true;
    }

    private boolean released() {
        if (people != PlayerVolumes.current()) return false; // see voiceChanged, which follows
        return mixer != null && mixer.released();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)) return true;
        if (mixer == null) return false;
        mixer.scrolled(scrollY);
        return true;
    }

    @Override
    public void removed() {
        released();
        Meters.watched = false;
        Config.saveKaraokeLatency();
        left = true;
        super.removed();
    }
}
