package com.sneakyav.client.voice;

import com.sneakyav.client.audio.Speaker;

/**
 * What the blocks around do to sound: how many walls are between two places, and how the room echoes that somebody
 * stands in. Knows blocks only through {@link World}. Not for more than one thread.
 */
final class Acoustics {
    interface World {
        /** How much of a wall this block is where the line from one point to the other goes through it, {@code length} blocks long. A full stone block straight through is 1. */
        double wall(int x, int y, int z, double[] from, double[] to, double length);

        /** How much sound this block swallows, 0 to 1, if it's in the way of that line; below 0 if not. */
        double soaks(int x, int y, int z, double[] from, double[] to);
    }

    /** More walls than this sound the same. */
    static final double MOST = 2;
    /** Sound finds its way round up to this many blocks aside, at a cost for each: next to a doorway one is heard almost as in it. */
    private static final int ASIDE = 3;
    private static final double ASIDE_COST = 0.12;
    /** Over a longer way than this only the straight line counts: it is a lot of blocks, and a doorway makes no difference. */
    private static final double NEAR = 96;
    /** Directions felt for the room, and how far. */
    static final int RAYS = 48;
    private static final double REACH = 40;
    /** Echo shorter than the first isn't heard as a room; from the second on it is at its loudest. */
    private static final double LEAST_SECONDS = 0.7, FULL_SECONDS = 2.5, MOST_SECONDS = 3, LOUDEST = 0.35;

    private final World world;
    private final double[] hits = new double[RAYS], soaked = new double[RAYS];
    private int ray;

    Acoustics(World world) {
        this.world = world;
    }

    /** Walls between an ear and a sound by the way that has the least, 0 to {@link #MOST}. The blocks the two are in don't count. */
    float walls(double[] ear, double[] sound) {
        double least = through(ear, sound, ear, sound, MOST);
        if (least == 0 || Math.hypot(Math.hypot(sound[0] - ear[0], sound[2] - ear[2]), sound[1] - ear[1]) > NEAR) return (float) least;
        double dx = sound[0] - ear[0], dz = sound[2] - ear[2], across = Math.hypot(dx, dz);
        double sx = across < 0.01 ? 1 : -dz / across, sz = across < 0.01 ? 0 : dx / across;
        for (int aside = 1; aside <= ASIDE; aside++) { // every one, or a doorway of one block is missed
            double cost = aside * ASIDE_COST;
            for (int way = 0; way < 4 && cost < least; way++) {
                double side = way == 0 ? aside : way == 1 ? -aside : 0, up = way == 2 ? aside : way == 3 ? -aside : 0;
                double[] a = {ear[0] + sx * side, ear[1] + up, ear[2] + sz * side};
                double[] b = {sound[0] + sx * side, sound[1] + up, sound[2] + sz * side};
                double sum = cost + through(ear, a, ear, sound, least);
                if (sum < least) sum += through(sound, b, ear, sound, least);
                if (sum < least) sum += through(a, b, ear, sound, least);
                least = Math.min(least, sum);
            }
        }
        return (float) least;
    }

    /** Walls on a straight line, not counting the blocks {@code ear} and {@code sound} are in. Stops at {@code enough}. */
    private double through(double[] from, double[] to, double[] ear, double[] sound, double enough) {
        double[] sum = {0};
        walk(from, to, (x, y, z, length) -> {
            if (!in(ear, x, y, z) && !in(sound, x, y, z)) sum[0] += world.wall(x, y, z, from, to, length);
            return sum[0] < enough;
        });
        return Math.min(sum[0], enough);
    }

    private static boolean in(double[] at, int x, int y, int z) {
        return Math.floor(at[0]) == x && Math.floor(at[1]) == y && Math.floor(at[2]) == z;
    }

    /** Feels out {@code rays} more directions from {@code ear}. After {@link #RAYS} of them {@link #room} is all of here. */
    void feel(double[] ear, int rays) {
        for (int i = 0; i < rays; i++) {
            int n = ray;
            ray = (ray + 1) % RAYS;
            // evenly over a sphere
            double y = 1 - (2 * n + 1.0) / RAYS, flat = Math.sqrt(1 - y * y), turn = n * Math.PI * (3 - Math.sqrt(5));
            double[] to = {ear[0] + REACH * flat * Math.cos(turn), ear[1] + REACH * y, ear[2] + REACH * flat * Math.sin(turn)};
            hits[n] = 0;
            soaked[n] = 1; // out in the open nothing comes back
            double[] gone = {0};
            walk(ear, to, (bx, by, bz, length) -> {
                double soaks = in(ear, bx, by, bz) ? -1 : world.soaks(bx, by, bz, ear, to);
                if (soaks < 0) {
                    gone[0] += length;
                    return true;
                }
                hits[n] = Math.max(gone[0], 0.5);
                soaked[n] = soaks;
                return false;
            });
        }
    }

    /** The echo there, by Sabine: larger rooms ring longer, soft or open ones shorter. */
    Speaker.Room room() {
        double far = 0, soaks = 0;
        int walls = 0;
        for (int i = 0; i < RAYS; i++) {
            soaks += soaked[i];
            if (hits[i] > 0) {
                far += hits[i];
                walls++;
            }
        }
        if (walls == 0) return Speaker.Room.NONE;
        // 0.161 V / (S a), with 4 V / S the way sound goes between two walls, a little more than from inside to a wall. The
        // more is open, the less that holds: a field's ground is far away in most directions, and still no room
        double seconds = Math.min(0.161 / 4 * (far / walls * 1.1) / (soaks / RAYS) * walls / RAYS, MOST_SECONDS);
        double level = LOUDEST * Math.clamp((seconds - LEAST_SECONDS) / (FULL_SECONDS - LEAST_SECONDS), 0, 1);
        return level == 0 ? Speaker.Room.NONE : new Speaker.Room((float) seconds, (float) level);
    }

    private interface Step {
        /** A block the line goes through for {@code length} blocks. False to stop. */
        boolean block(int x, int y, int z, double length);
    }

    /** Every block on the line, in order. */
    private static void walk(double[] from, double[] to, Step step) {
        double[] d = {to[0] - from[0], to[1] - from[1], to[2] - from[2]};
        double length = Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
        int[] at = new int[3], way = new int[3];
        double[] next = new double[3], each = new double[3];
        for (int i = 0; i < 3; i++) {
            at[i] = (int) Math.floor(from[i]);
            way[i] = d[i] < 0 ? -1 : 1;
            each[i] = d[i] == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / d[i]);
            next[i] = d[i] == 0 ? Double.POSITIVE_INFINITY : (d[i] < 0 ? from[i] - at[i] : at[i] + 1 - from[i]) * each[i];
        }
        double t = 0;
        while (t < 1) {
            int i = next[0] <= next[1] && next[0] <= next[2] ? 0 : next[1] <= next[2] ? 1 : 2;
            double end = Math.min(next[i], 1);
            if (end > t && !step.block(at[0], at[1], at[2], (end - t) * length)) return;
            t = end;
            at[i] += way[i];
            next[i] += each[i];
        }
    }
}
