package com.sneakysoundclient;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** What the mixer screen lists, in order. No Minecraft classes here, so it can be tested alone. */
public final class MixerModel {

    /** Header keys for the players you can hear and everyone else. */
    public static final String NEAR = "~near", FAR = "~far";

    /**
     * {@code display} is the name the tab list shows (a character's name), {@code name} the account's. {@code near}: in
     * voice range, so this is probably someone you can hear (see {@link #near}).
     */
    public record Person(UUID id, String name, String display, boolean near) {
    }

    /** A volume category a server plugin registered. */
    public record Sound(String id, String name, String description) {
    }

    /**
     * The groups of the sounds tab, in the order they are shown. A slider is in the group whose {@code prefix} its id
     * is or starts with ("music", "music_brickton"), or that lists its id. Every group but {@link #OTHER} has a volume
     * of its own, which its sliders are a share of (see {@link GroupVolumes}).
     */
    public enum Group {
        MUSIC("music", "Background music", "", Set.of()),
        VEHICLES("vehicle", "Vehicles", "This server has no vehicle sliders yet", Set.of()),
        PALADINS("paladin", "Paladins", "", Set.of()),
        ENVIRONMENT("env", "Environment", "This server has no environment sliders yet", Set.of("birds")),
        PLAYERS("player", "Boom boxes and jukeboxes", "", Set.of("boom_boxes", "jukeboxes")),
        OTHER(null, "Other sounds", "", Set.of());

        private final String prefix, title, none;
        private final Set<String> ids;

        Group(String prefix, String title, String none, Set<String> ids) {
            this.prefix = prefix;
            this.title = title;
            this.none = none;
            this.ids = ids;
        }

        /** The name its volume is kept under, or null for the group that has none. */
        public String mix() {
            return prefix;
        }

        public String key() {
            return "#" + name().toLowerCase(Locale.ROOT);
        }
    }

    public sealed interface Row permits Header, Entry, Note {
    }

    /** {@code mix} is the group whose volume this header's slider sets, or null for a header with no slider. */
    public record Header(String key, String title, int count, boolean collapsed, String mix) implements Row {
    }

    /**
     * One volume: a player's when {@code player} is set, else the category {@code sound}'s. In a group with a volume
     * of its own ({@code mix}), the row's volume is a share of the group's.
     */
    public record Entry(UUID player, String sound, String title, String subtitle, String mix) implements Row {
    }

    /** A line of text where a group has nothing to list. */
    public record Note(String text) implements Row {
    }

    private MixerModel() {
    }

    /**
     * The players you can hear first, as they are the ones whose volume you are most likely to change: "In voice range",
     * then "Everyone else", each by name. When nobody is in range it is one plain list by name. Searching shows every
     * match, whatever is collapsed.
     */
    public static List<Row> players(List<Person> people, String filter, Set<String> collapsed) {
        String wanted = filter.toLowerCase(Locale.ROOT).trim();
        List<Person> shown = people.stream()
                .filter(person -> matches(person.name(), wanted) || matches(person.display(), wanted))
                .sorted(Comparator.comparing(MixerModel::label, String.CASE_INSENSITIVE_ORDER))
                .toList();
        List<Row> rows = new ArrayList<>();
        List<Person> near = shown.stream().filter(Person::near).toList();
        if (near.isEmpty()) {
            shown.forEach(person -> rows.add(entry(person)));
            return rows;
        }
        section(rows, NEAR, "In voice range", near, wanted, collapsed);
        section(rows, FAR, "Everyone else", shown.stream().filter(person -> !person.near()).toList(), wanted, collapsed);
        return rows;
    }

    private static void section(List<Row> rows, String key, String title, List<Person> members, String wanted, Set<String> collapsed) {
        if (members.isEmpty()) return;
        boolean closed = wanted.isEmpty() && collapsed.contains(key);
        rows.add(new Header(key, title, members.size(), closed, null));
        if (!closed) members.forEach(person -> rows.add(entry(person)));
    }

    /**
     * Whether you probably hear someone: they share your voice chat group, or they are within the server's voice
     * distance of you. {@code distance} is null when their player isn't loaded around you (another world, or further
     * than you can see); {@code range} is 0 or less while voice chat isn't connected. Whispering and isolated groups
     * aren't modelled.
     */
    public static boolean near(Double distance, double range, UUID theirGroup, UUID ownGroup) {
        if (ownGroup != null && ownGroup.equals(theirGroup)) return true;
        return distance != null && range > 0 && distance <= range;
    }

    /**
     * The sounds tab: a header per {@link Group}, with the group's volume, and the group's sliders under it. The
     * vehicle and environment groups are always shown, with a note when the server has no slider for them. Searching
     * shows every match, whatever is collapsed, and only the groups that have one.
     */
    public static List<Row> sounds(List<Sound> sounds, String filter, Set<String> collapsed) {
        String wanted = filter.toLowerCase(Locale.ROOT).trim();
        Map<Group, List<Row>> groups = new EnumMap<>(Group.class);
        for (Group group : Group.values()) groups.put(group, new ArrayList<>());
        for (Sound sound : sounds) {
            if (matches(sound.name(), wanted) || matches(sound.description(), wanted)) {
                Group group = group(sound.id());
                groups.get(group).add(new Entry(null, sound.id(), sound.name(), sound.description(), group.mix()));
            }
        }
        List<Row> rows = new ArrayList<>();
        groups.forEach((group, members) -> {
            if (members.isEmpty() && (group.none.isEmpty() || !wanted.isEmpty())) return;
            boolean closed = wanted.isEmpty() && collapsed.contains(group.key());
            rows.add(new Header(group.key(), group.title, members.size(), closed, group.mix()));
            if (closed) return;
            if (members.isEmpty()) rows.add(new Note(group.none));
            else rows.addAll(members);
        });
        return rows;
    }

    /** Which group a server's slider is in, going by its id. */
    public static Group group(String id) {
        for (Group group : Group.values()) {
            if (group.ids.contains(id)) return group;
            if (group.prefix != null && (id.equals(group.prefix) || id.startsWith(group.prefix + "_"))) return group;
        }
        return Group.OTHER;
    }

    private static Entry entry(Person person) {
        boolean named = !person.display().isBlank() && !person.display().equalsIgnoreCase(person.name());
        return new Entry(person.id(), null, label(person), named ? person.name() : "", null);
    }

    private static String label(Person person) {
        return person.display().isBlank() ? person.name() : person.display();
    }

    private static boolean matches(String text, String wanted) {
        return wanted.isEmpty() || text.toLowerCase(Locale.ROOT).contains(wanted);
    }
}
