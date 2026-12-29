package com.sneakyav.client.voice;

import com.sneakyav.client.audio.Ears;
import com.sneakyav.client.audio.Speaker;
import net.minecraft.client.Minecraft;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntPredicate;

/** Keeps up with the walls around who is heard, and the room the player is in: a part of it every tick, for the voices' thread to read. */
final class SoundSurroundings {
    /** Each speaker is looked at every this many ticks, but no more than so many in one; and the room is felt out bit by bit. */
    private static final int EVERY = 4, MOST_A_TICK = 8, RAYS_A_TICK = 6;
    /** A sound of the server's that carries further than this is meant to be heard as it is: bells, announcements. */
    private static final double FAR_SOUND = 64;

    private final SoundBlocks blocks = new SoundBlocks();
    private final Acoustics acoustics = new Acoustics(blocks);
    private final Map<Integer, Float> walls = new ConcurrentHashMap<>();
    /** The tick each speaker was last looked at. */
    private final Map<Integer, Integer> looked = new HashMap<>();
    private volatile Speaker.Room room = Speaker.Room.NONE;
    private int tick;
    private boolean felt;

    /** Client thread. @param sound whether a number is a sound of the server's rather than a voice */
    void tick(Minecraft game, boolean on, Map<Integer, double[]> placed, IntPredicate sound) {
        Ears.Pose pose = Ears.now();
        if (!on || placed.isEmpty() || game.level == null || pose == null) {
            clear();
            return;
        }
        tick++;
        double[] ear = {pose.position().x, pose.position().y, pose.position().z};
        walls.keySet().retainAll(placed.keySet());
        looked.keySet().retainAll(placed.keySet());
        blocks.level = game.level;
        try {
            due(placed.keySet(), looked, tick).forEach(id -> {
                double[] at = placed.get(id);
                if (at == null) return; // stopped just now
                looked.put(id, tick);
                double dx = at[0] - ear[0], dy = at[1] - ear[1], dz = at[2] - ear[2];
                boolean far = dx * dx + dy * dy + dz * dz > at[3] * at[3]; // nothing of it is heard
                walls.put(id, at[3] > FAR_SOUND && sound.test(id) ? VoicePlayer.Surroundings.AS_IT_IS : far ? 0 : acoustics.walls(ear, at));
            });
            // all of it at once when somebody starts, so the first word has the right room
            acoustics.feel(ear, felt ? RAYS_A_TICK : Acoustics.RAYS);
            felt = true;
            room = acoustics.room();
        } finally {
            blocks.level = null; // or it would keep a world alive that the player left
        }
    }

    /** Those to look at now: new ones first, then whoever waited longest. */
    static List<Integer> due(Set<Integer> ids, Map<Integer, Integer> looked, int tick) {
        return ids.stream().filter(id -> tick - looked.getOrDefault(id, tick - EVERY) >= EVERY)
                .sorted(Comparator.comparingInt(id -> looked.containsKey(id) ? looked.get(id) - tick : Integer.MIN_VALUE))
                .limit(MOST_A_TICK).toList();
    }

    /** Client thread: nothing known holds any more, such as when another session begins. */
    void clear() {
        walls.clear();
        looked.clear();
        room = Speaker.Room.NONE;
        felt = false;
    }

    float walls(int id) {
        return walls.getOrDefault(id, 0f);
    }

    Speaker.Room room() {
        return room;
    }
}
