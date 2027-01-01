package com.sneakyav.client.audio;

import com.mojang.blaze3d.platform.InputConstants;
import com.sneakyav.client.audio.MixerModel.Entry;
import com.sneakyav.client.audio.MixerModel.Header;
import com.sneakyav.client.audio.MixerModel.Row;
import com.sneakyav.client.audio.voice.PlayerVolumes;
import com.sneakyav.client.audio.voice.SoundVolumes;
import com.sneakyav.client.audio.voice.VoiceChat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.PlayerFaceExtractor;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.PlayerSkin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The list of the Players and Server sounds tabs, as SneakyVoiceMixer had it: players with the ones in voice range
 * first, or the sounds server plugins play, in groups. Every row is a Simple Voice Chat volume, so its own screen shows
 * the same values, except that a group has a volume of its own and its rows are a share of it (see
 * {@link GroupVolumes}). Each volume also has a mute button, which goes back to what it was.
 */
final class MixerView {

    /** A slider is its setting over a meter of what is heard from the row. */
    private static final int ROW = 20, SETTING = 12, METER = 3, SLIDER_HEIGHT = SETTING + METER, FACE = 12, SCROLLBAR = 4, MUTE = 40;
    private static final int LEVEL = 0xFF4FC3F7, LEVEL_TRACK = 0xFF0C1418;
    private static final int WHITE = 0xFFFFFFFF, DIM = 0xFFA0A0A0, TALKING = 0xFF55FF55;
    static final int PANEL = 0xB0101010;
    /** How wide the list and its search row get; what is over the controls goes to the names. */
    static final int WIDEST = 400;
    private static final int HEADER = 0xC0303844, HOVER = 0x30FFFFFF;
    private static final int TRACK = 0xFF202020, FILL = 0xFF3C8F4A, BOOST = 0xFFB8862B, MUTED = 0xFF8F3C3C;
    private static final int BUTTON = 0xFF505050;
    /** How near 100% a drag has to be to land on it exactly, as a share of the highest volume. */
    private static final double SNAP = 0.015;

    // By name: 26.3 numbers the buttons differently from 26.2, and one jar runs on both
    private static final int LEFT_BUTTON = InputConstants.getKey("key.mouse.left").getValue();
    private static final int RIGHT_BUTTON = InputConstants.getKey("key.mouse.right").getValue();

    // Kept for the session, like Simple Voice Chat's own screen does
    private static final Set<String> COLLAPSED = new HashSet<>();
    /** "Heard now" on the Players tab: only the players there is sound from. */
    private static boolean heardOnly;
    /** "All sounds" on the Server sounds tab: every slider, not only the ones there is sound from. */
    private static boolean allSounds;

    private final Minecraft minecraft = Minecraft.getInstance();
    private final Font font = minecraft.font;
    /** One of them: the players, or the server's sounds. */
    private final PlayerVolumes people;
    private final SoundVolumes voice;
    private final boolean players;
    private final int left, right, top, bottom, sliderWidth;
    private String filter = "";
    private double scroll;
    private List<Row> rows = List.of();
    /** The accounts on the server this frame, on the Players tab: rows held still may be of one who has left. */
    private Set<UUID> present = Set.of();
    /** What the rows were last built for. */
    private String built;
    /** The row whose slider the mouse is dragging: an entry, or a group's header. */
    private Row dragging;
    /** Its volume when the drag began. */
    private double draggedFrom;

    MixerView(PlayerVolumes people, SoundVolumes voice, int width, int top, int bottom) {
        this.people = people;
        this.voice = voice;
        this.players = people != null;
        int panel = Math.min(width - 20, WIDEST);
        this.left = (width - panel) / 2;
        this.right = left + panel;
        this.top = top;
        this.bottom = bottom;
        this.sliderWidth = panel < 330 ? 90 : 110;
    }

    void filter(String text) {
        if (!text.equals(filter)) scroll = 0;
        filter = text;
    }

    /** Whether a tab lists only what there is sound from. Server sounds does until "All sounds" is on. */
    private static boolean heardOnly(boolean players) {
        return players ? heardOnly : !allSounds;
    }

    /** The button beside a tab's search box. */
    static void toggle(boolean players) {
        if (players) heardOnly = !heardOnly;
        else allSounds = !allSounds;
    }

    /** What that button says; {@code works} is {@link #canFilter}: without it a tab lists everything. */
    static String toggleLabel(boolean players, boolean works) {
        boolean only = works && heardOnly(players);
        return players ? "Heard now: " + (only ? "on" : "off") : "All sounds: " + (only ? "off" : "on");
    }

    /** Whether a tab can list only what there is sound from: without voice chat's levels it would only hide. */
    static boolean canFilter(PlayerVolumes people, SoundVolumes voice) {
        return people != null ? people.playerLevels() : voice.categoryLevels();
    }

    private boolean only() {
        return heardOnly(players) && canFilter(people, voice);
    }

    /** The server's character name, or the tab list's while it has sent none. */
    private String character(UUID id) {
        String name = CharacterNames.LIVE.of(id);
        if (name != null) return name;
        ClientPacketListener connection = minecraft.getConnection();
        PlayerInfo info = connection == null ? null : connection.getPlayerInfo(id);
        Component shown = info == null ? null : info.getTabListDisplayName();
        return shown == null ? "" : shown.getString().trim();
    }

    /**
     * Their head: from the tab list, else from their player as loaded around you, which keeps it where a tab list plugin
     * lists players under other ids, else the default one, so the names still line up.
     */
    private PlayerSkin skin(UUID id) {
        ClientPacketListener connection = minecraft.getConnection();
        PlayerInfo info = connection == null ? null : connection.getPlayerInfo(id);
        if (info != null) return info.getSkin();
        Player loaded = minecraft.level == null ? null : minecraft.level.getPlayerByUUID(id);
        return loaded instanceof AbstractClientPlayer player ? player.getSkin() : DefaultPlayerSkin.get(id);
    }

    /** A player's row whose player has left: it keeps its place and does nothing. */
    private boolean gone(Row row) {
        return row instanceof Entry entry && entry.player() != null && !present.contains(entry.player());
    }

    private static Set<UUID> ids(List<PlayerVolumes.Account> accounts) {
        return accounts.stream().map(PlayerVolumes.Account::id).collect(Collectors.toSet());
    }

    /** {@code accounts} are the players on the server, for the Players tab. */
    private List<Row> build(List<PlayerVolumes.Account> accounts) {
        long now = System.nanoTime();
        if (!players) {
            List<MixerModel.Sound> sounds = HeardSliders.live().among(voice.sounds(), voice.categories());
            if (only()) sounds = sounds.stream().filter(sound -> Meters.LIVE.heard(Meters.sound(sound.id()), now)).toList();
            return MixerModel.sounds(sounds, filter, COLLAPSED);
        }
        double range = people.range();
        UUID ownGroup = people.ownGroup();
        List<MixerModel.Person> found = new ArrayList<>();
        for (PlayerVolumes.Account account : accounts) {
            if (only() && !Meters.LIVE.heard(Meters.player(account.id()), now)) continue;
            boolean near = MixerModel.near(distance(account.id()), range, account.group(), ownGroup);
            found.add(new MixerModel.Person(account.id(), account.name(), character(account.id()), near));
        }
        return MixerModel.players(found, filter, COLLAPSED);
    }

    /** How far that player is from you, or null when they aren't loaded around you. */
    private Double distance(UUID id) {
        if (minecraft.player == null || minecraft.level == null) return null;
        Player other = minecraft.level.getPlayerByUUID(id);
        return other == null ? null : (double) other.distanceTo(minecraft.player);
    }

    private int maxScroll() {
        return Math.max(0, rows.size() * ROW - (bottom - top));
    }

    void render(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        // A row under the mouse's hand stays where it is: the list isn't rebuilt while one of its controls is pointed at
        // or dragged, unless the search or the toggle changed
        List<PlayerVolumes.Account> accounts = players ? people.players() : List.of();
        present = ids(accounts);
        String wanted = only() + " " + filter;
        if (!(only() && wanted.equals(built) && (dragging != null || onControls(mouseX, mouseY)))) rows = build(accounts);
        built = wanted;
        scroll = Math.clamp(scroll, 0, maxScroll());

        graphics.fill(left, top, right, bottom, PANEL);
        graphics.enableScissor(left, top, right, bottom);
        int y = top - (int) scroll;
        for (Row row : rows) {
            if (y + ROW > top && y < bottom) {
                boolean hovered = mouseX >= left && mouseX < right && mouseY >= Math.max(y, top) && mouseY < Math.min(y + ROW, bottom);
                switch (row) {
                    case Header header -> header(graphics, header, y, hovered);
                    case Entry entry -> entry(graphics, entry, y, hovered, mouseX, mouseY);
                }
            }
            y += ROW;
        }
        graphics.disableScissor();

        int max = maxScroll();
        if (max > 0) {
            int view = bottom - top;
            int bar = Math.max(12, view * view / (rows.size() * ROW));
            int at = top + (int) ((view - bar) * scroll / max);
            graphics.fill(right - SCROLLBAR, at, right, at + bar, 0xFF808080);
        }
        if (rows.isEmpty()) graphics.centeredText(font, empty(), (left + right) / 2, (top + bottom) / 2 - 4, DIM);
        graphics.centeredText(font, footer(), (left + right) / 2, bottom + 4, DIM);
    }

    private void header(GuiGraphicsExtractor graphics, Header header, int y, boolean hovered) {
        graphics.fill(left, y + 1, right, y + ROW - 1, HEADER);
        if (hovered) graphics.fill(left, y + 1, right, y + ROW - 1, HOVER);
        String count = String.valueOf(header.count());
        int countRight = header.mix() == null ? right - 10 : muteX() - 6;
        String title = (header.collapsed() ? "+ " : "- ") + header.title();
        graphics.text(font, font.plainSubstrByWidth(title, countRight - font.width(count) - 4 - left - 6), left + 6, y + 6, WHITE);
        graphics.text(font, count, countRight - font.width(count), y + 6, DIM);
        if (header.mix() != null) {
            double volume = MixerVolumes.get(header);
            mute(graphics, y, volume);
            slider(graphics, y, volume, null, groupLevel(header.mix()));
        }
    }

    private void mute(GuiGraphicsExtractor graphics, int y, double volume) {
        int x = muteX();
        int muteY = y + (ROW - SLIDER_HEIGHT) / 2;
        graphics.fill(x, muteY, x + MUTE, muteY + SLIDER_HEIGHT, volume <= 0 ? MUTED : BUTTON);
        graphics.centeredText(font, volume <= 0 ? "Unmute" : "Mute", x + MUTE / 2, muteY + 3, WHITE);
    }

    private void entry(GuiGraphicsExtractor graphics, Entry entry, int y, boolean hovered, int mouseX, int mouseY) {
        if (hovered) graphics.fill(left, y, right, y + ROW, HOVER);
        // A slider in a group sits under the group's own
        int textX = left + (entry.mix() != null ? 14 : 6);
        boolean talking = false;
        if (entry.player() != null) {
            PlayerFaceExtractor.extractRenderState(graphics, skin(entry.player()), textX, y + (ROW - FACE) / 2, FACE);
            textX += FACE + 5;
            talking = people.talking(entry.player());
        }
        int room = muteX() - 6 - textX;
        if (entry.player() != null) {
            // the rows may be held still, the names never are: one hidden or changed shows at once
            String character = present.contains(entry.player()) ? character(entry.player()) : "";
            Entry now = MixerModel.entry(new MixerModel.Person(entry.player(), entry.account(), character, false));
            String[] names = MixerModel.names(now.title(), now.subtitle(), room, 4, font::width);
            graphics.text(font, names[0], textX, y + 6, talking ? TALKING : WHITE);
            graphics.text(font, names[1], textX + font.width(names[0]) + 4, y + 6, DIM);
            if (hovered && mouseX >= textX && mouseX < textX + room) {
                List<Component> full = new ArrayList<>();
                full.add(Component.literal(now.title()));
                if (!now.subtitle().isEmpty()) full.add(Component.literal("(" + now.subtitle() + ")"));
                graphics.setComponentTooltipForNextFrame(font, full, mouseX, mouseY);
            }
        } else {
            String title = font.plainSubstrByWidth(entry.title(), room);
            graphics.text(font, title, textX, y + 6, WHITE);
            int used = font.width(title) + 6;
            if (!entry.subtitle().isEmpty() && room - used > 20) {
                graphics.text(font, font.plainSubstrByWidth(entry.subtitle(), room - used), textX + used, y + 6, DIM);
            }
        }
        double volume = MixerVolumes.get(entry);
        mute(graphics, y, volume);
        String key = entry.player() != null ? Meters.player(entry.player()) : Meters.sound(entry.sound());
        slider(graphics, y, volume, entry.mix() == null ? null : MixerVolumes.heard(entry), Meters.LIVE.level(key, System.nanoTime()));
    }

    /** A group's sounds together, listed or not. */
    private double groupLevel(String mix) {
        long now = System.nanoTime();
        return Meters.combined(voice.categories().stream()
                .filter(slider -> mix.equals(MixerModel.group(slider).mix()))
                .mapToDouble(slider -> Meters.LIVE.level(Meters.sound(slider), now)).toArray());
    }

    /** {@code heard} is what a share of a group's volume comes to, shown beside the share when they differ. */
    private void slider(GuiGraphicsExtractor graphics, int y, double volume, Double heard, double level) {
        int sliderX = sliderX();
        int sliderY = y + (ROW - SLIDER_HEIGHT) / 2;
        int filled = (int) Math.round(sliderWidth * Math.clamp(volume / GroupVolumes.MAX, 0, 1));
        graphics.fill(sliderX, sliderY, sliderX + sliderWidth, sliderY + SETTING, TRACK);
        graphics.fill(sliderX, sliderY, sliderX + filled, sliderY + SETTING, volume > 1 ? BOOST : FILL);
        if (volume <= 0) graphics.fill(sliderX, sliderY, sliderX + sliderWidth, sliderY + SETTING, MUTED);
        int meterY = sliderY + SETTING;
        graphics.fill(sliderX, meterY, sliderX + sliderWidth, meterY + METER, LEVEL_TRACK);
        graphics.fill(sliderX, meterY, sliderX + (int) Math.round(sliderWidth * level), meterY + METER, LEVEL);
        // The mark at 100%, where a drag snaps
        int normal = sliderX + (int) Math.round(sliderWidth / GroupVolumes.MAX);
        graphics.fill(normal, sliderY, normal + 1, sliderY + SETTING, 0x80FFFFFF);
        String label = volume <= 0 ? "Muted" : percent(volume);
        if (volume > 0 && heard != null && Math.round(heard * 100) != Math.round(volume * 100)) {
            label += heard <= 0 ? " (muted)" : " (" + percent(heard) + ")";
        }
        graphics.centeredText(font, label, sliderX + sliderWidth / 2, sliderY + 2, WHITE);
    }

    private static String percent(double volume) {
        return Math.round(volume * 100) + "%";
    }

    private int sliderX() {
        return right - SCROLLBAR - 6 - sliderWidth;
    }

    private int muteX() {
        return sliderX() - 4 - MUTE;
    }

    private Component empty() {
        boolean more = only() && !players;
        if (!filter.isBlank()) return Component.literal(more ? "Nothing playing matches. Try All sounds" : "Nothing matches");
        if (more) return Component.literal("Nothing is playing. All sounds lists every slider");
        if (only()) return Component.literal("Nobody is talking right now");
        return Component.literal(players ? "Nobody else is here" : "No sounds heard yet");
    }

    private Component footer() {
        String hint = "Drag to set, right-click for 100%";
        double range = players ? people.range() : 0;
        if (!players || range <= 0) return Component.literal(hint);
        String reach = "Voice range: " + Math.round(range) + " blocks" + (people instanceof VoiceChat ? " or your group" : "");
        String both = reach + "  |  " + hint;
        return Component.literal(font.width(both) <= right - left ? both : reach);
    }

    private boolean onControls(double mouseX, double mouseY) {
        Row row = rowAt(mouseX, mouseY);
        boolean slides = row instanceof Entry || (row instanceof Header header && header.mix() != null);
        return slides && mouseX >= muteX() && mouseX < sliderX() + sliderWidth;
    }

    private Row rowAt(double mouseX, double mouseY) {
        if (mouseX < left || mouseX >= right || mouseY < top || mouseY >= bottom) return null;
        int index = (int) ((mouseY - top + scroll) / ROW);
        return index >= 0 && index < rows.size() ? rows.get(index) : null;
    }

    boolean clicked(MouseButtonEvent event) {
        Row row = rowAt(event.x(), event.y());
        if (players) present = ids(people.players()); // someone may have left since the last frame
        if (gone(row)) return true;
        boolean slides = row instanceof Entry || (row instanceof Header header && header.mix() != null);
        if (slides && event.x() >= muteX() && event.x() < muteX() + MUTE) {
            if (event.button() == LEFT_BUTTON) MixerVolumes.toggleMute(row);
            return true;
        }
        if (slides && event.x() >= sliderX() && event.x() < sliderX() + sliderWidth) {
            if (event.button() == RIGHT_BUTTON) {
                MixerVolumes.set(row, 1);
                MixerVolumes.save(row);
            } else if (event.button() == LEFT_BUTTON) {
                dragging = row;
                draggedFrom = MixerVolumes.get(row);
                drag(event.x());
            }
            return true;
        }
        if (row instanceof Header header && event.button() == LEFT_BUTTON) {
            if (!COLLAPSED.remove(header.key())) COLLAPSED.add(header.key());
            return true;
        }
        return false;
    }

    boolean dragged(MouseButtonEvent event) {
        if (dragging == null) return false;
        if (!gone(dragging)) drag(event.x());
        return true;
    }

    /** Lets go of a drag, keeping where it got to. False if there was none. */
    boolean released() {
        if (dragging == null) return false;
        if (!gone(dragging)) {
            MixerVolumes.draggedToMute(dragging, draggedFrom);
            MixerVolumes.save(dragging);
        }
        dragging = null;
        return true;
    }

    private void drag(double mouseX) {
        double share = Math.clamp((mouseX - sliderX()) / sliderWidth, 0, 1);
        if (Math.abs(share - 1 / GroupVolumes.MAX) < SNAP) share = 1 / GroupVolumes.MAX;
        MixerVolumes.set(dragging, Math.round(share * GroupVolumes.MAX * 100) / 100.0);
    }

    void scrolled(double scrollY) {
        scroll = Math.clamp(scroll - scrollY * ROW * 2, 0, maxScroll());
    }
}
