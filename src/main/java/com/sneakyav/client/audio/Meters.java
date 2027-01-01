package com.sneakyav.client.audio;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * What is being heard from each row of the volume tabs, for its meter and for listing only what is heard now. Sources
 * report a peak with the time it reaches the ear; the meter rises to it at once and falls at a steady rate, in dB so
 * quiet sounds show.
 * {@link #add} takes no lock and may be called from any thread; everything else is the client thread's. No Minecraft
 * classes here, so it can be tested alone.
 */
final class Meters {

    /** The bottom of the meter: quieter shows nothing. */
    static final double FLOOR_DB = -60;
    static final double FALL_DB_PER_SECOND = 40;
    /** A row counts as heard this long after its last sound, so pauses in speech don't make it flicker. */
    static final long HOLD_NANOS = 5_000_000_000L;
    /** Reports the client thread hasn't taken yet: more are dropped. */
    static final int MOST_WAITING = 4096;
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

    private record Report(String key, double peak, long at, int epoch) {
    }

    private static final class Row {
        final PriorityQueue<Report> pending = new PriorityQueue<>(Comparator.comparingLong((Report r) -> r.at));
        double db = Double.NEGATIVE_INFINITY;
        long at;
        boolean heard;
        long heardAt;
    }

    private final Queue<Report> waiting = new ConcurrentLinkedQueue<>();
    private final AtomicInteger count = new AtomicInteger();
    /** Goes up with every {@link #clear}: reports made before it are ignored. */
    private volatile int epoch;
    private final Map<String, Row> rows = new HashMap<>();

    /**
     * Sound arriving for a row, heard at {@code atNanos} with this peak (1 is full scale) after every volume. A peak of 0
     * still counts as arriving: that is a sound you have turned off.
     */
    void add(String key, double peak, long atNanos) {
        if (!Double.isFinite(peak)) return;
        if (count.incrementAndGet() > MOST_WAITING) {
            count.decrementAndGet();
            return;
        }
        waiting.add(new Report(key, peak, atNanos, epoch));
    }

    private void take() {
        for (Report report = waiting.poll(); report != null; report = waiting.poll()) {
            count.decrementAndGet();
            if (report.epoch != epoch) continue;
            Row row = rows.computeIfAbsent(report.key, k -> new Row());
            row.pending.add(report);
            if (row.pending.size() > MOST_PENDING) row.pending.poll();
        }
    }

    /** Every client tick while the menu is open: takes what was reported and drops the rows whose hold is over. */
    void tick(long now) {
        take();
        rows.values().removeIf(row -> {
            catchUp(row, now);
            return row.pending.isEmpty() && now - row.heardAt >= HOLD_NANOS;
        });
    }

    /** Nothing is heard any more: the connection changed. */
    void clear() {
        epoch++;
        take();
        rows.clear();
    }

    /** How many rows are kept. */
    int size() {
        return rows.size();
    }

    /** How much of the meter is filled now, 0 to 1. */
    double level(String key, long now) {
        take();
        Row row = rows.get(key);
        if (row == null) return 0;
        catchUp(row, now);
        return row.heard ? fraction(fallen(row, now)) : 0;
    }

    /** Whether it has had sound in the last {@link #HOLD_NANOS}. */
    boolean heard(String key, long now) {
        take();
        Row row = rows.get(key);
        if (row == null) return false;
        catchUp(row, now);
        return row.heard && now - row.heardAt < HOLD_NANOS;
    }

    private static void catchUp(Row row, long now) {
        while (!row.pending.isEmpty() && row.pending.peek().at - now <= 0) {
            Report report = row.pending.poll();
            double db = report.peak > 0 ? 20 * Math.log10(report.peak) : Double.NEGATIVE_INFINITY;
            double was = row.heard ? fallen(row, report.at) : Double.NEGATIVE_INFINITY;
            row.db = Math.max(was, db);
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
