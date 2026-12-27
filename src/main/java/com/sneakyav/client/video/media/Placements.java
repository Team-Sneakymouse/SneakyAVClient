package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * Where the server's screens are (SCREEN), with an index from map id to screen so a SCREEN costs its own map count to
 * check, not every placed screen's. A map belongs to one screen: a SCREEN using a map another screen has is refused.
 * At most {@code max} screens, and new or changed definitions at most {@link #BURST} at once, then
 * {@link #PER_SECOND} a second (one that is the same again is free): each one can make the client rebuild a screen.
 * Client thread only.
 */
public final class Placements {
    static final int BURST = 64, PER_SECOND = 8;

    public enum Outcome { UNCHANGED, NEW, CHANGED, REFUSED }

    private final int max;
    private final Map<Integer, VideoMessage.Screen> placed = new HashMap<>();
    private final Map<Integer, Integer> mapOwner = new HashMap<>();
    private double tokens = BURST;
    private long at;
    /** Why the last SCREEN was refused, for the log. */
    public String refusal;

    public Placements(int max) {
        this.max = max;
    }

    /** Places or redefines {@code s} at {@code now} (nanos). */
    public Outcome place(VideoMessage.Screen s, long now) {
        VideoMessage.Screen old = placed.get(s.id());
        if (s.equals(old)) return Outcome.UNCHANGED;
        if (old == null && placed.size() >= max) return refuse("more than " + max + " screens placed");
        if (s.kind() == VideoMessage.KIND_MAPS) {
            for (int m : s.mapIds()) {
                Integer owner = mapOwner.get(m);
                if (owner != null && owner != s.id()) return refuse("its maps are screen " + owner + "'s");
            }
        }
        tokens = Math.min(BURST, tokens + (at == 0 ? 0 : Math.max(0, now - at) * PER_SECOND / 1e9));
        at = now;
        if (tokens < 1) return refuse("screens change too often");
        tokens -= 1;
        if (old != null) unindex(old);
        placed.put(s.id(), s);
        if (s.kind() == VideoMessage.KIND_MAPS) for (int m : s.mapIds()) mapOwner.put(m, s.id());
        return old == null ? Outcome.NEW : Outcome.CHANGED;
    }

    private Outcome refuse(String why) {
        refusal = why;
        return Outcome.REFUSED;
    }

    public VideoMessage.Screen get(int id) {
        return placed.get(id);
    }

    public void remove(int id) {
        VideoMessage.Screen s = placed.remove(id);
        if (s != null) unindex(s);
    }

    private void unindex(VideoMessage.Screen s) {
        if (s.kind() == VideoMessage.KIND_MAPS) for (int m : s.mapIds()) mapOwner.remove(m, s.id());
    }

    public void clear() {
        placed.clear();
        mapOwner.clear();
    }

    public Collection<VideoMessage.Screen> all() {
        return placed.values();
    }
}
