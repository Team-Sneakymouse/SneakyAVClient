package com.sneakysoundclient;

import com.sneakysoundclient.MixerModel.Entry;
import com.sneakysoundclient.MixerModel.Header;
import com.sneakysoundclient.MixerModel.Note;
import com.sneakysoundclient.MixerModel.Person;
import com.sneakysoundclient.MixerModel.Row;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MixerModelTest {

    // Ben and Dan are in voice range, Anna and Cleo aren't
    private final Person anna = new Person(new UUID(0, 2), "anna_acct", "Anna Vale", false);
    private final Person ben = new Person(new UUID(0, 3), "Ben", "", true);
    private final Person cleo = new Person(new UUID(0, 4), "cleo", "Cleo", false);
    private final Person dan = new Person(new UUID(0, 5), "dan", "", true);
    private final List<Person> everyone = List.of(dan, cleo, ben, anna);

    private static List<String> describe(List<Row> rows) {
        return rows.stream().map(row -> switch (row) {
            case Header header -> "[" + header.title() + " " + header.count() + (header.collapsed() ? " closed" : "") + "]";
            case Note note -> "<" + note.text() + ">";
            case Entry entry -> entry.title() + (entry.subtitle().isEmpty() ? "" : " (" + entry.subtitle() + ")");
        }).toList();
    }

    @Test
    void playersInVoiceRangeComeFirstEachByName() {
        assertEquals(List.of("[In voice range 2]", "Ben", "dan", "[Everyone else 2]", "Anna Vale (anna_acct)", "Cleo"),
                describe(MixerModel.players(everyone, "", Set.of())));
    }

    @Test
    void aCollapsedSectionKeepsItsCountAndHidesItsPlayers() {
        assertEquals(List.of("[In voice range 2]", "Ben", "dan", "[Everyone else 2 closed]"),
                describe(MixerModel.players(everyone, "", Set.of(MixerModel.FAR))));
    }

    @Test
    void searchingMatchesEitherNameAndOpensCollapsedSections() {
        assertEquals(List.of("Anna Vale (anna_acct)"), describe(MixerModel.players(everyone, "ACCT", Set.of(MixerModel.FAR))));
        assertEquals(List.of("[In voice range 1]", "dan", "[Everyone else 1]", "Anna Vale (anna_acct)"),
                describe(MixerModel.players(everyone, "a", Set.of(MixerModel.NEAR, MixerModel.FAR))));
    }

    @Test
    void withNobodyInRangeItIsOneListByName() {
        List<Person> far = List.of(cleo, anna, new Person(ben.id(), "Ben", "", false));
        assertEquals(List.of("Anna Vale (anna_acct)", "Ben", "Cleo"), describe(MixerModel.players(far, "", Set.of(MixerModel.FAR))));
    }

    @Test
    void inRangeMeansWithinTheVoiceDistanceOrInYourGroup() {
        UUID group = new UUID(1, 1), other = new UUID(1, 2);
        assertTrue(MixerModel.near(48.0, 48, null, null));
        assertFalse(MixerModel.near(48.5, 48, null, null));
        assertFalse(MixerModel.near(null, 48, null, null), "not loaded around you");
        assertFalse(MixerModel.near(1.0, 0, null, null), "voice chat not connected");
        assertTrue(MixerModel.near(null, 0, group, group), "your group, anywhere");
        assertFalse(MixerModel.near(null, 48, other, group));
        assertFalse(MixerModel.near(null, 48, null, null), "no group is not a shared group");
    }

    private final List<MixerModel.Sound> sounds = List.of(
            new MixerModel.Sound("~other", "Everything else", ""),
            new MixerModel.Sound("birds", "Birds", ""),
            new MixerModel.Sound("boom_boxes", "Boom Boxes", "Mixtapes played on boom boxes"),
            new MixerModel.Sound("music_boss", "Boss fights", ""),
            new MixerModel.Sound("music_brickton", "Brickton", ""),
            new MixerModel.Sound("sendsound", "Sounds", "Voices and sounds from the world"));

    @Test
    void soundsAreInGroupsWithANoteWhereTheServerHasNoSlider() {
        List<Row> rows = MixerModel.sounds(sounds, "", Set.of("#players"));
        assertEquals(
                List.of("[Background music 2]", "Boss fights", "Brickton", "[Vehicles 0]", "<This server has no vehicle sliders yet>",
                        "[Environment 1]", "Birds", "[Boom boxes and jukeboxes 1 closed]",
                        "[Other sounds 2]", "Everything else", "Sounds (Voices and sounds from the world)"),
                describe(rows));
        // A group has a volume of its own, which its sliders are a share of; the rest are plain sliders
        assertEquals("music", ((Header) rows.get(0)).mix());
        assertEquals("music", ((Entry) rows.get(2)).mix());
        assertEquals("env", ((Entry) rows.get(6)).mix());
        assertNull(((Header) rows.get(8)).mix());
        assertNull(((Entry) rows.get(9)).mix());
    }

    @Test
    void searchingSoundsShowsOnlyGroupsWithAMatch() {
        assertEquals(List.of("[Other sounds 1]", "Sounds (Voices and sounds from the world)"),
                describe(MixerModel.sounds(sounds, "world", Set.of("#other"))));
    }

    @Test
    void slidersGoToAGroupByTheirId() {
        assertEquals(MixerModel.Group.MUSIC, MixerModel.group("music"));
        assertEquals(MixerModel.Group.MUSIC, MixerModel.group("music_paladinmoc"));
        assertEquals(MixerModel.Group.VEHICLES, MixerModel.group("vehicle_engine"));
        assertEquals(MixerModel.Group.PALADINS, MixerModel.group("paladin_chase"));
        assertEquals(MixerModel.Group.ENVIRONMENT, MixerModel.group("env_pipes"));
        assertEquals(MixerModel.Group.ENVIRONMENT, MixerModel.group("birds"));
        assertEquals(MixerModel.Group.PLAYERS, MixerModel.group("jukeboxes"));
        assertEquals(MixerModel.Group.OTHER, MixerModel.group("musical"));
        assertEquals(MixerModel.Group.OTHER, MixerModel.group("tv"));
    }

    @Test
    void aSlidersShareOfItsGroupIsWhatItPlaysAt() {
        GroupVolumes volumes = new GroupVolumes(Map.of(), Map.of());
        volumes.setGroup("music", 0.5);
        volumes.setShare("music_brickton", 0.5);
        assertEquals(0.25, volumes.volume("music", "music_brickton"));
        // Never over Simple Voice Chat's highest volume
        volumes.setGroup("music", 3);
        volumes.setShare("music_brickton", 2);
        assertEquals(4, volumes.volume("music", "music_brickton"));
    }

    @Test
    void aNewSliderGetsTheShareThatKeepsItsVolume() {
        GroupVolumes volumes = new GroupVolumes(Map.of("music", 0.5), Map.of());
        assertFalse(volumes.knows("music_brickton"));
        assertNull(volumes.sync("music", "music_brickton", 0.2));
        assertEquals(0.4, volumes.share("music_brickton"));
        assertTrue(volumes.takeChanged());
        assertNull(volumes.sync("music", "music_brickton", 0.2));
        assertFalse(volumes.takeChanged());
    }

    @Test
    void aSliderMovedInAnotherScreenIsPutBack() {
        GroupVolumes volumes = new GroupVolumes(Map.of("music", 0.5), Map.of("music_brickton", 0.5));
        assertNull(volumes.sync("music", "music_brickton", 0.25));
        assertEquals(0.25, volumes.sync("music", "music_brickton", 0.75));
        assertEquals(0.5, volumes.share("music_brickton"));
        assertFalse(volumes.takeChanged());
    }

    @Test
    void aSliderMovedInVoiceChatsOwnScreenKeepsItsVolume() {
        GroupVolumes volumes = new GroupVolumes(Map.of("music", 0.5), Map.of("music_brickton", 0.5));
        assertNull(volumes.sync("music", "music_brickton", 0.25, false));
        assertNull(volumes.sync("music", "music_brickton", 0.75, true));
        assertEquals(1.5, volumes.share("music_brickton"));
        assertTrue(volumes.takeChanged());
        assertNull(volumes.sync("music", "music_brickton", 0.75, false));
        // Muted to 0 there: the share goes to 0 too
        assertNull(volumes.sync("music", "music_brickton", 0, true));
        assertEquals(0.0, volumes.share("music_brickton"));
        // Past what a share can give, it lands on the most it can
        GroupVolumes quiet = new GroupVolumes(Map.of("music", 0.5), Map.of("music_brickton", 1.0));
        assertNull(quiet.sync("music", "music_brickton", 0.5, false));
        assertEquals(2.0, quiet.sync("music", "music_brickton", 4.0, true), 1e-9);
        assertEquals(4, quiet.share("music_brickton"));
    }

    @Test
    void aStaleFileIsntFollowedWhenASliderFirstTurnsUpWithVoiceChatsScreenOpen() {
        // Known from an earlier game, but Simple Voice Chat's file says 0: put back, even with its screen open
        GroupVolumes volumes = new GroupVolumes(Map.of("music", 0.5), Map.of("music_brickton", 1.0));
        assertEquals(0.5, volumes.sync("music", "music_brickton", 0, true));
        assertEquals(1.0, volumes.share("music_brickton"));
        assertFalse(volumes.takeChanged());
        // Moved there after that, it is followed
        assertNull(volumes.sync("music", "music_brickton", 0.25, true));
        assertEquals(0.5, volumes.share("music_brickton"));
    }

    @Test
    void aMutedGroupPutsBackSlidersMovedInVoiceChatsOwnScreen() {
        GroupVolumes volumes = new GroupVolumes(Map.of("music", 0.0), Map.of("music_brickton", 0.5));
        assertEquals(0.0, volumes.sync("music", "music_brickton", 0.3, true));
        assertEquals(0.5, volumes.share("music_brickton"));
    }

    @Test
    void aNewSlidersShareIsNeverOverTheHighestVolume() {
        GroupVolumes volumes = new GroupVolumes(Map.of("music", 0.1), Map.of());
        assertEquals(0.4, volumes.sync("music", "music_brickton", 1.0), 1e-9);
        assertEquals(4, volumes.share("music_brickton"));
    }

    @Test
    void aMutedGroupKeepsItsSlidersSilentAndTheirShares() {
        GroupVolumes volumes = new GroupVolumes(Map.of("music", 0.0), Map.of("music_brickton", 0.5));
        assertNull(volumes.sync("music", "music_brickton", 0));
        assertEquals(0.0, volumes.sync("music", "music_brickton", 0.3));
        assertEquals(0.5, volumes.share("music_brickton"));
        // A slider first seen while its group is muted keeps the volume it had as its share
        assertEquals(0.0, volumes.sync("music", "music_royal", 0.8));
        assertEquals(0.8, volumes.share("music_royal"));
    }

    @Test
    void savedValuesThatArentVolumesAreLeftAtTheirDefaults() {
        Map<String, Double> groups = new HashMap<>();
        groups.put("music", null);
        groups.put("env", Double.NaN);
        groups.put("vehicle", -1.0);
        groups.put("paladin", 9.0);
        Map<String, Double> shares = new HashMap<>();
        shares.put("music_brickton", null);
        shares.put("birds", 0.3);
        GroupVolumes volumes = new GroupVolumes(groups, shares);
        assertEquals(1, volumes.group("music"));
        assertEquals(1, volumes.group("env"));
        assertEquals(1, volumes.group("vehicle"));
        assertEquals(4, volumes.group("paladin"));
        assertFalse(volumes.knows("music_brickton"));
        assertEquals(0.3, volumes.share("birds"));
        assertEquals(Map.of("paladin", 4.0), volumes.groups());
        assertEquals(1, new GroupVolumes(null, null).group("music"));
    }

    @Test
    void aMutedRowRemembersWhatItGoesBackTo() {
        GroupVolumes volumes = new GroupVolumes(null, null);
        assertEquals(1, volumes.beforeMute("group:music"), "muted by dragging, before anything was kept");
        volumes.remember("group:music", 0.4);
        assertTrue(volumes.takeChanged());
        assertEquals(0.4, volumes.beforeMute("group:music"));
        volumes.remember("group:music", 0);
        assertEquals(0.4, volumes.beforeMute("group:music"), "muting what is silent keeps the old volume");
        volumes.forget("group:music");
        assertTrue(volumes.takeChanged());
        assertEquals(Map.of(), volumes.muted());
    }

    @Test
    void theCharactersNameGetsMostOfTheRoomAndEitherGetsWhatTheOtherLeaves() {
        java.util.function.ToIntFunction<String> width = String::length;
        String title = "Aldric the Bold of the North", account = "a_very_long_name";
        assertArrayEquals(new String[] {title, "(" + account + ")"}, MixerModel.names(title, account, 60, 1, width));
        // both long: a third for the account
        assertArrayEquals(new String[] {"Aldric the Bold o...", "(a_ver...)"}, MixerModel.names(title, account, 31, 1, width));
        // a short account leaves its room to the character's name, and the other way round
        assertArrayEquals(new String[] {"Aldric the Bol...", "(bo)"}, MixerModel.names(title, "bo", 22, 1, width));
        assertArrayEquals(new String[] {"Bo", "(a_very...)"}, MixerModel.names("Bo", account, 14, 1, width));
        // under 3 letters of the account would remain: it is left out
        assertArrayEquals(new String[] {"Aldric the Bold ...", ""}, MixerModel.names(title, account, 19, 1, width));
        assertArrayEquals(new String[] {"steve", ""}, MixerModel.names("steve", "", 18, 1, width));
    }

    @Test
    void onlyWhatIsHeardLeavesNoEmptyGroups() {
        List<MixerModel.Sound> heard = List.of(new MixerModel.Sound("vehicle_horn", "Horns", ""));
        List<MixerModel.Row> rows = MixerModel.sounds(heard, "", java.util.Set.of(), true);
        assertEquals(2, rows.size(), rows.toString());
        assertEquals("Vehicles", ((MixerModel.Header) rows.get(0)).title());
        assertEquals(List.of(), MixerModel.sounds(List.of(), "", java.util.Set.of(), true));
    }
}
