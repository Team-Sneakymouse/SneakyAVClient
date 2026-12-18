package com.sneakysoundclient;

import java.util.Comparator;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What is being heard from each row of the volume tabs, for its meter and for "Heard now". Sources report a peak with
 * the time it reaches the ear; the meter rises to it at once and falls at a steady rate, in dB so quiet sounds show.
 * Voices can report from their own thread. No Minecraft classes here, so it can be tested alone.
 */
final class Meters {

    /** The bottom of the meter: quieter shows nothing. */
    static final double FLOOR_DB = -60;
    static final double FALL_DB_PER_SECOND = 40;
    /** A row counts as heard this long after its last sound, so pauses in speech don't make it flicker. */
    static final long HOLD_NANOS = 5_000_000_000L;
    /** Reports not heard yet, per row: far more than any buffer holds. */
    private static final int MOST_PENDING = 256;

    static final Meters LIVE = new Meters();
    /** Whether the menu is open: sources do nothing while it isn't. */
    static volatile boolean watched;

    static String player(Object id) {
        return "p:" + id;
    }

    static String sound(String id) {
        return "s:" + id;
    }

    private record Report(long at, double db) {
    }

    private static final class Row {
        final PriorityQueue<Report> pending = new PriorityQueue<>(Comparator.comparingLong((Report r) -> r.at));
        double db = Double.NEGATIVE_INFINITY;
        long at;
        boolean heard;
        long heardAt;
    }

    private final Map<String, Row> rows = new ConcurrentHashMap<>();

    /**
     * Sound arriving for a row, heard at {@code atNanos} with this peak (1 is full scale) after every volume. A peak of 0
     * still counts as arriving: that is a sound you have turned off.
     */
    void add(String key, double peak, long atNanos) {
        Row row = rows.computeIfAbsent(key, k -> new Row());
        synchronized (row) {
            row.pending.add(new Report(atNanos, peak > 0 ? 20 * Math.log10(peak) : Double.NEGATIVE_INFINITY));
            if (row.pending.size() > MOST_PENDING) row.pending.poll();
        }
    }

    /** How much of the meter is filled now, 0 to 1. */
    double level(String key, long now) {
        Row row = rows.get(key);
        if (row == null) return 0;
        synchronized (row) {
            catchUp(row, now);
            return row.heard ? fraction(fallen(row, now)) : 0;
        }
    }

    /** Whether it has had sound in the last {@link #HOLD_NANOS}. */
    boolean heard(String key, long now) {
        Row row = rows.get(key);
        if (row == null) return false;
        synchronized (row) {
            catchUp(row, now);
            return row.heard && now - row.heardAt < HOLD_NANOS;
        }
    }

    private static void catchUp(Row row, long now) {
        while (!row.pending.isEmpty() && row.pending.peek().at - now <= 0) {
            Report report = row.pending.poll();
            double was = row.heard ? fallen(row, report.at) : Double.NEGATIVE_INFINITY;
            row.db = Math.max(was, report.db);
            row.at = report.at;
            row.heardAt = report.at;
            row.heard = true;
        }
    }

    private static double fallen(Row row, long now) {
        return row.db - FALL_DB_PER_SECOND * Math.max(0, now - row.at) / 1e9;
    }

    /** The meter for sounds heard together: their powers added up. */
    static double combined(double[] levels) {
        double power = 0;
        for (double level : levels) {
            if (level > 0) power += Math.pow(10, (FLOOR_DB - level * FLOOR_DB) / 10);
        }
        return power > 0 ? fraction(10 * Math.log10(power)) : 0;
    }

    static double fraction(double db) {
        return Math.clamp((db - FLOOR_DB) / -FLOOR_DB, 0, 1);
    }
}
