package com.sneakysoundclient;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/** One PLAY: waits for the file, decodes it and feeds 960-sample frames to SVC, paced by the synced server clock. */
public final class Playback implements Runnable {

    public static final int FRAME = 960;
    private static final long LATE_NANOS = 60_000_000L; // further behind than this: skip ahead
    private static final long LEAD_NANOS = 40_000_000L; // frames are handed to voice chat this early
    private static final Map<Long, Playback> ACTIVE = new ConcurrentHashMap<>();

    final long playId;
    final String hash;
    final long startServerNanos;
    final long fromSample;
    final float volume;
    final boolean karaoke;
    private volatile boolean stopped;

    private Playback(long playId, String hash, long startServerNanos, long fromSample, float volume, boolean karaoke) {
        this.playId = playId;
        this.hash = hash.toLowerCase();
        this.startServerNanos = startServerNanos;
        this.fromSample = fromSample;
        this.volume = volume;
        this.karaoke = karaoke;
    }

    public static void start(long playId, String hash, long startServerNanos, long fromSample, float volume,
                             boolean karaoke) {
        if (VoiceOutput.get() == null) return; // no Simple Voice Chat: nothing to play through
        Playback playback = new Playback(playId, hash, startServerNanos, fromSample, volume, karaoke);
        Playback old = ACTIVE.put(playId, playback);
        if (old != null) old.stopped = true;
        Thread thread = new Thread(playback, "SneakySoundClient play " + playId);
        thread.setDaemon(true);
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    public static void stop(long playId) {
        Playback playback = ACTIVE.remove(playId);
        if (playback != null) playback.stopped = true;
    }

    public static void stopAll() {
        ACTIVE.values().forEach(p -> p.stopped = true);
        ACTIVE.clear();
    }

    /** The active karaoke play, if any. */
    static Playback karaoke() {
        for (Playback p : ACTIVE.values()) if (p.karaoke && !p.stopped) return p;
        return null;
    }

    /** Track position (48 kHz samples) at the given server time. */
    long positionAt(long serverNanos) {
        return fromSample + Math.floorDiv((serverNanos - startServerNanos) * 48L, 1_000_000L); // 48 samples per ms
    }

    private long serverTimeOf(long sample) {
        return startServerNanos + (sample - fromSample) * 1_000_000_000L / AudioDecoder.RATE;
    }

    @Override
    public void run() {
        try {
            // Wait for the file (PLAY may arrive before the last CHUNK) and for a clock sample.
            Path file;
            long waitStart = System.nanoTime();
            boolean warned = false;
            while ((file = SneakySoundClient.cache.file(hash)) == null || !SneakySoundClient.CLOCK.isSynced()) {
                if (stopped) return;
                if (!warned && System.nanoTime() - waitStart > 5_000_000_000L) {
                    warned = true;
                    SneakySoundClient.LOGGER.warn("Play {} still waiting after 5 s: file {}, clock {}", playId,
                            file == null ? "not here yet" : "ready", SneakySoundClient.CLOCK.isSynced() ? "synced" : "not synced");
                }
                LockSupport.parkNanos(50_000_000L);
            }
            SneakySoundClient.LOGGER.info("Playing {} from sample {}{}", file.getFileName(), fromSample, karaoke ? " (karaoke)" : "");
            short[] pcm = AudioDecoder.decode(file);
            Consumer<short[]> channel = VoiceOutput.get().openChannel();
            Clock clock = SneakySoundClient.CLOCK;

            long next = Math.max(fromSample, positionAt(clock.serverNow()));
            short[] frame = new short[FRAME];
            while (!stopped && next < pcm.length) {
                long due = serverTimeOf(next);
                long now = clock.serverNow();
                if (now - due > LATE_NANOS) {
                    next = positionAt(now); // late: skip ahead, never drift
                    continue;
                }
                // Hand frames over a little early: if voice chat's queue ever runs dry it inserts 100 ms of silence
                // and this play stays that much later for good. The lead is a constant delay, covered by
                // karaoke-latency-ms.
                if (due - LEAD_NANOS > now) LockSupport.parkNanos(due - LEAD_NANOS - now);
                if (stopped) break;
                for (int i = 0; i < FRAME; i++) {
                    long s = next + i;
                    float v = s >= 0 && s < pcm.length ? pcm[(int) s] * volume : 0;
                    frame[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
                }
                channel.accept(frame.clone());
                next += FRAME;
            }
        } catch (Exception e) {
            SneakySoundClient.LOGGER.warn("Playback {} failed: {}", playId, e.toString());
        } finally {
            ACTIVE.remove(playId, this);
        }
    }
}
