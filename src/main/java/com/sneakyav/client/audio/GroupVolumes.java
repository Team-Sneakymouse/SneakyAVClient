package com.sneakyav.client.audio;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * A volume per group of sliders, and each slider's share of it: a group at 50% with a slider at 50% plays that slider
 * at 25%. Simple Voice Chat only knows the result, so the group volumes and the shares are ours to keep, and ours
 * win, except for a slider moved in Simple Voice Chat's own screen while it is open. No Minecraft classes here, so it can be tested
 * alone.
 */
public final class GroupVolumes {

    /** The highest a volume, a group's volume or a share is set to: 200%. Simple Voice Chat's own screen goes to 400%. */
    public static final double MAX = 2.0;

    /** A server names the sliders, and each one's share is saved: no more than this many. */
    static final int MOST = 1000;

    private final Map<String, Double> groups = new HashMap<>();
    private final Map<String, Double> shares = new HashMap<>();
    /** What a row muted with its button goes back to. */
    private final Map<String, Double> muted = new HashMap<>();
    /**
     * Sliders {@link #sync} has seen since the game started. Until then a slider's volume is whatever Simple Voice
     * Chat's file held, which may be stale, so it is put back and not followed.
     */
    private final Set<String> synced = new HashSet<>();
    private boolean changed;

    /** Entries that aren't a volume (missing, not a number, below 0) are left out, so they're at their defaults. */
    public GroupVolumes(Map<String, Double> groups, Map<String, Double> shares) {
        keep(groups, this.groups);
        keep(shares, this.shares);
    }

    private static void keep(Map<String, Double> from, Map<String, Double> to) {
        if (from == null) return;
        from.forEach((key, value) -> {
            if (key != null && value != null && value >= 0 && value <= Double.MAX_VALUE) to.put(key, Math.min(MAX, value));
        });
    }

    public Map<String, Double> groups() {
        return Map.copyOf(groups);
    }

    public Map<String, Double> shares() {
        return Map.copyOf(shares);
    }

    public Map<String, Double> muted() {
        return Map.copyOf(muted);
    }

    /** Adds what was saved for muted rows, dropping entries that aren't a volume to go back to. */
    public void restoreMuted(Map<String, Double> saved) {
        keep(saved, muted);
        muted.values().removeIf(volume -> volume <= 0);
    }

    /** The row {@code key} was muted while at {@code volume}. */
    public void remember(String key, double volume) {
        volume = valid(volume);
        if (volume <= 0) return;
        muted.put(key, volume);
        changed = true;
    }

    /** What the row went back to before it was muted, 100% if that isn't known. */
    public double beforeMute(String key) {
        return muted.getOrDefault(key, 1.0);
    }

    /** The row is heard again: nothing to go back to. */
    public void forget(String key) {
        if (muted.remove(key) != null) changed = true;
    }

    public double group(String group) {
        return groups.getOrDefault(group, 1.0);
    }

    /** Whether {@link #sync} has seen this slider, so it has a share. */
    public boolean knows(String slider) {
        return shares.containsKey(slider);
    }

    public double share(String slider) {
        return shares.getOrDefault(slider, 1.0);
    }

    /** What the slider plays at: its share of its group's volume, at most {@link #MAX}. */
    public double volume(String group, String slider) {
        return Math.min(MAX, group(group) * share(slider));
    }

    public void setGroup(String group, double volume) {
        groups.put(group, valid(volume));
    }

    public void setShare(String slider, double share) {
        shares.put(slider, valid(share));
    }

    /**
     * A volume from outside as one we can keep: Simple Voice Chat hands on whatever its file holds. Not finite is 100%,
     * anything else is from 0 to {@link #MAX}.
     */
    static double valid(double volume) {
        return Double.isFinite(volume) ? Math.clamp(volume, 0, MAX) : 1.0;
    }

    /** A volume of Simple Voice Chat's as it plays it, so also above {@link #MAX}. Not finite is 100%. */
    static double played(double volume) {
        return Double.isFinite(volume) ? Math.max(0, volume) : 1.0;
    }

    /** True once after {@link #sync} changed anything worth writing to disk. */
    public boolean takeChanged() {
        boolean was = changed;
        changed = false;
        return was;
    }

    /**
     * Run often for every slider in a group, with the volume Simple Voice Chat has for it now. A slider seen for the
     * first time gets the share that gives that volume (at most {@link #MAX}), so joining changes nothing by ear.
     * From then on its volume is ours: returns the volume to set the slider to when Simple Voice Chat has another
     * (it was moved in its own screen), or null when it's right.
     */
    public Double sync(String group, String slider, double volume) {
        return sync(group, slider, volume, false);
    }

    /**
     * Like {@link #sync(String, String, double)}, but with {@code follow} (Simple Voice Chat's own screen is open, so
     * a different volume is the player moving its slider) the share changes to give that volume instead of it being
     * put back. In a muted group no share gives a sound, so there it is still put back, and so is a slider seen for
     * the first time since the game started, as its volume then comes from Simple Voice Chat's file.
     */
    public Double sync(String group, String slider, double volume, boolean follow) {
        if (shares.size() >= MOST && !shares.containsKey(slider)) return null;
        double of = group(group);
        boolean seen = !synced.add(slider);
        double usable = valid(volume); // what isn't usable as it is gets set to ours below
        if (!shares.containsKey(slider)) {
            // In a muted group no share gives a sound, so it keeps the volume it had for when the group is back
            shares.put(slider, Math.min(MAX, of > 0 ? usable / of : usable));
            changed = true;
        } else if (follow && seen && of > 0 && !same(usable, volume(group, slider))) {
            shares.put(slider, Math.min(MAX, usable / of));
            changed = true;
        }
        double ours = volume(group, slider);
        return same(volume, ours) ? null : ours;
    }

    private static boolean same(double a, double b) {
        return Math.abs(a - b) < 0.0005;
    }
}
