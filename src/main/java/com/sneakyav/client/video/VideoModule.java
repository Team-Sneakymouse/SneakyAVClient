package com.sneakyav.client.video;

import com.mojang.blaze3d.vertex.PoseStack;
import com.sneakyav.client.core.Warn;
import com.sneakyav.client.core.ClockSync;
import com.sneakyav.client.video.decode.Dav1dDecoder;
import com.sneakyav.client.video.decode.Natives;
import com.sneakyav.client.video.media.Budget;
import com.sneakyav.client.video.media.HttpSegmentSource;
import com.sneakyav.client.video.media.Limits;
import com.sneakyav.client.video.media.PushSource;
import com.sneakyav.client.video.media.Schedule;
import com.sneakyav.client.video.media.SegmentSource;
import com.sneakyav.client.video.media.StreamPlayer;
import com.sneakyav.protocol.CoreMessage;
import com.sneakyav.protocol.VideoMessage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The video module: AV1 screens on maps and quads. Everything here runs on the client thread (messages arrive there,
 * and the render hooks run there); decoding runs on one thread per screen, limited by a shared pool.
 *
 * <p>Developer switches (system properties): {@code sneakyav.planeSets} (1-4, default 3) plane-texture sets per
 * screen; {@code sneakyav.batchUploads} (default true) upload every screen before converting any;
 * {@code sneakyav.allowedHosts} extra origin hosts, comma separated; {@code sneakyav.maxScreens} (default 16);
 * {@code sneakyav.videoMemoryMiB} (default 384) GPU textures, decoded frames and decoders (estimated) of all awake
 * screens together;
 * {@code sneakyav.pushMemoryMiB} (default 48) pushed segments of all screens together;
 * {@code sneakyav.maxGpuObjects} (default 4096) GPU textures and buffers of all awake screens together.
 */
public final class VideoModule {
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");

    static final int DECODE_THREADS = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 4));
    static final int MAX_SCREENS = Integer.getInteger("sneakyav.maxScreens", 16);
    /** Clamped here, once: everything else (GPU objects, memory, the ring) takes it as it is. */
    static final int PLANE_SETS = Math.max(1, Math.min(4, Integer.getInteger("sneakyav.planeSets", 3)));
    static final boolean BATCH_UPLOADS = Boolean.parseBoolean(System.getProperty("sneakyav.batchUploads", "true"));
    public static final Set<String> ALLOWED_HOSTS = Arrays.stream(System.getProperty("sneakyav.allowedHosts", "").split(","))
            .map(s -> s.trim().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
    private static final long STATUS_EVERY_NANOS = 5_000_000_000L;
    /** Without a clock sample by then, play on the local clock rather than never (a server that never answers PING). */
    private static final long CLOCK_WAIT_NANOS = 3_000_000_000L;

    private final Budget videoMemory = new Budget("video", Long.getLong("sneakyav.videoMemoryMiB", 384L) << 20);
    private final Budget pushMemory = new Budget("push", Long.getLong("sneakyav.pushMemoryMiB", 48L) << 20);
    private final Budget gpuObjects = new Budget("GPU objects", Long.getLong("sneakyav.maxGpuObjects", 4096L));
    /** GPU side and player builds per screen (each PLAY, changed SCREEN or wake): 4 at once, then one per 2 s. */
    private final com.sneakyav.client.video.media.WakeLimit wakes = new com.sneakyav.client.video.media.WakeLimit(4, 2_000_000_000L);

    private final ClockSync clock;
    private final Consumer<VideoMessage> send;
    private final Consumer<CoreMessage> sendCore;
    private final Supplier<String> connectedHost;
    private final Semaphore pool = new Semaphore(DECODE_THREADS);
    /** A few more placed than playing is normal (placed, not started yet); never an unbounded number. */
    private final com.sneakyav.client.video.media.Placements placed = new com.sneakyav.client.video.media.Placements(MAX_SCREENS * 4);
    private final Map<Integer, VideoScreen> screens = new HashMap<>();
    private final Map<Integer, Stats> stats = new HashMap<>();
    private boolean enabled;
    private String decoder;
    private final com.sneakyav.client.video.media.PushAcks acks = new com.sneakyav.client.video.media.PushAcks();

    public VideoModule(ClockSync clock, Consumer<VideoMessage> send, Consumer<CoreMessage> sendCore, Supplier<String> connectedHost) {
        this.clock = clock;
        this.send = send;
        this.sendCore = sendCore;
        this.connectedHost = connectedHost;
    }

    /** Loads the decoder. Without one the module stays off and the server treats this player as vanilla. */
    public void init(Path cacheDir) {
        try {
            Path lib = Natives.dav1d(cacheDir);
            Dav1dDecoder.load(lib);
            try (Dav1dDecoder d = new Dav1dDecoder(1)) {
                decoder = d.name();
            }
            LOG.info("SneakyAV video: {} from {}, {} decode threads, {} plane sets", decoder, lib, DECODE_THREADS, PLANE_SETS);
        } catch (Natives.Unavailable | RuntimeException | LinkageError e) {
            LOG.warn("SneakyAV video off: {}", e.getMessage());
        }
    }

    /** This module's handshake entry, or null when it can't play video here. */
    public CoreMessage.Module handshake() {
        if (decoder == null) return null;
        int caps = VideoMessage.CAP_AV1 | VideoMessage.CAP_MAPS | VideoMessage.CAP_QUADS | VideoMessage.CAP_HTTP
                | VideoMessage.CAP_PUSH | VideoMessage.CAP_ACK;
        return new CoreMessage.Module(VideoMessage.MODULE, VideoMessage.VERSION, caps, List.of(3840, 2160, MAX_SCREENS));
    }

    /** Screens with a playback (for tests). */
    int screenCount() {
        return screens.size();
    }

    /** Pushed bytes held by every screen (for tests). */
    long pushBytesHeld() {
        return pushMemory.used();
    }

    /** For tests: the budget awake screens reserve from (a player still ending holds part of it). */
    com.sneakyav.client.video.media.Budget videoMemory() {
        return videoMemory;
    }

    /** A screen, or null (for tests). */
    VideoScreen screenOf(int id) {
        return screens.get(id);
    }

    /** A screen's push source, or null (for tests). */
    PushSource pushOf(int id) {
        VideoScreen vs = screens.get(id);
        return vs == null ? null : vs.push();
    }

    /** The server turned the module on (or off) in WELCOME. */
    public void setEnabled(boolean on) {
        enabled = on && decoder != null;
        if (!enabled) clear();
    }

    public void receive(VideoMessage m) {
        if (!enabled) return;
        switch (m) {
            case VideoMessage.Screen s -> screen(s);
            case VideoMessage.Play p -> play(p);
            case VideoMessage.Stop s -> {
                placed.remove(s.screen());
                VideoScreen vs = screens.remove(s.screen());
                stats.remove(s.screen());
                if (vs != null) vs.close();
            }
            case VideoMessage.Token t -> {
                VideoScreen vs = screens.get(t.screen());
                if (vs != null && vs.http() != null) {
                    try {
                        vs.setToken(t.token());
                    } catch (SecurityException e) {
                        Warn.warn(LOG, "token", "SneakyAV video: refused token for screen {}", t.screen());
                    }
                }
            }
            case VideoMessage.Mark mark -> send.accept(acks.mark(mark.epoch()));
            case VideoMessage.Segment s -> {
                VideoScreen vs = screens.get(s.screen());
                PushSource push = vs == null ? null : vs.push();
                if (push != null) push.onChunk(s.rendition(), s.index(), s.offset(), s.total(), s.data());
                VideoMessage.Ack ack = acks.chunk(s, System.nanoTime());
                if (ack != null) send.accept(ack);
            }
            default -> { } // FRAME is for live push, not built yet; c->s types never arrive here
        }
    }

    /**
     * SCREEN: where a screen is ({@link com.sneakyav.client.video.media.Placements}: a map belongs to one screen, and
     * how often screens may change is capped). A changed definition of a screen that plays starts it again on the new
     * one (its textures and tiles follow it).
     */
    private void screen(VideoMessage.Screen s) {
        switch (placed.place(s, System.nanoTime())) {
            case UNCHANGED -> {
                return;
            }
            case REFUSED -> {
                Warn.warn(LOG, "screen", "SneakyAV video: refused screen {}: {}", s.id(), placed.refusal);
                return;
            }
            default -> { }
        }
        VideoScreen vs = screens.remove(s.id());
        if (vs == null) return;
        VideoMessage.Play last = vs.replayable();
        // pushed segments keep coming for the same playback: the new screen takes over what has arrived, and whether
        // whether the old one was taking push (a visible screen moved a little plays on)
        PushSource keep = vs.takePush();
        boolean accept = vs.acceptPush;
        stats.remove(s.id());
        vs.close();
        if (last != null) play(last, keep, accept);
        else if (keep != null) keep.close();
    }

    private void play(VideoMessage.Play p) {
        VideoScreen current = screens.get(p.screen());
        play(p, null, current != null && current.acceptPush); // a new PLAY for a screen (a fallback to push): its state
    }

    /** @param reuse a push source to carry on with (a redefined screen), or null; closed if not used */
    private void play(VideoMessage.Play p, PushSource reuse, boolean acceptPush) {
        if (p.transport() != VideoMessage.TRANSPORT_HTTP && p.transport() != VideoMessage.TRANSPORT_PUSH) {
            Warn.warn(LOG, "play", "SneakyAV video: ignored PLAY for screen {}: unknown transport {}", p.screen(), p.transport());
            if (reuse != null) reuse.close();
            return;
        }
        if (reuse != null && p.transport() != VideoMessage.TRANSPORT_PUSH) {
            reuse.close();
            reuse = null;
        }
        VideoMessage.Screen s = placed.get(p.screen());
        if (s == null || !Limits.acceptable(s, p.manifest())) {
            Warn.warn(LOG, "play", "SneakyAV video: refused PLAY for screen {}", p.screen());
            if (reuse != null) reuse.close();
            return;
        }
        VideoScreen vs = screens.get(p.screen());
        if (vs == null && screens.size() >= MAX_SCREENS) {
            if (reuse != null) reuse.close();
            return;
        }
        // the source first: a PLAY whose origin is refused adds no screen
        SegmentSource source;
        PushSource push = null;
        HttpSegmentSource http = null;
        if (p.transport() == VideoMessage.TRANSPORT_HTTP) {
            try {
                source = http = new HttpSegmentSource(p.host(), p.port(), p.path(), p.token(), connectedHost.get(), ALLOWED_HOSTS);
            } catch (SecurityException e) {
                refuseOrigin(p.screen(), p, e.getMessage()); // an old playback of the screen goes too
                return;
            }
        } else {
            if (reuse != null) push = reuse; // a redefined screen carries on with what it had
            else push = new PushSource(5000, pushMemory); // the screen puts it to sleep until it wakes
            source = push;
        }
        if (vs == null) {
            vs = new VideoScreen(s, PLANE_SETS, videoMemory, gpuObjects, wakes, send);
            screens.put(p.screen(), vs);
        }
        VideoScreen target = vs;
        int id = p.screen();
        Runnable failed = () -> clientThread.execute(() -> {
            if (screens.get(id) == target && target.play() == p)
                send.accept(new VideoMessage.TransportFailed(id, p.transport(), "3 segments in a row failed", p.playback()));
        });
        long created = System.nanoTime();
        Schedule schedule = Schedule.of(p.manifest(), p.startServerNanos());
        int maxW = p.manifest().renditions().stream().mapToInt(VideoMessage.Rendition::width).max().orElseThrow();
        int maxH = p.manifest().renditions().stream().mapToInt(VideoMessage.Rendition::height).max().orElseThrow();
        SegmentSource src = source;
        VideoScreen.PlayerFactory factory = (memory, reserved) -> new StreamPlayer(schedule, src, clock::serverNow,
                () -> clock.synced() || System.nanoTime() - created > CLOCK_WAIT_NANOS, pool,
                target::rendition, () -> new Dav1dDecoder(1, maxW, maxH), failed, 2, 15, p.manifest().feed() + "-" + id, maxW, maxH, memory, reserved);
        vs.play(p, factory, push, http, acceptPush);
        stats.put(id, new Stats());
        // after the PLAY is installed: a refusal (now, if no lookup can be queued, or later) finds it to remove
        if (http != null && http.needsCheck()) checkOrigin(http, id, target, p);
    }

    /** Where work for the client thread goes (the game's; tests run it themselves). */
    java.util.concurrent.Executor clientThread = r -> Minecraft.getInstance().execute(r);

    /** Host-name lookups for PLAY origins: two at a time, at most 64 waiting (more are refused like a bad name). */
    /** Where origin checks run (tests swap it). */
    java.util.concurrent.Executor originChecks = VideoModule::check;

    private static void check(Runnable r) {
        ORIGIN_CHECKS.execute(r);
    }

    private static final java.util.concurrent.ExecutorService ORIGIN_CHECKS = new java.util.concurrent.ThreadPoolExecutor(
            2, 2, 30, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(64), r -> {
                Thread t = new Thread(r, "sneakyav-origin-check");
                t.setDaemon(true);
                return t;
            });

    /**
     * An origin given by host name is checked right away, off the client thread, so a refused one doesn't hold a
     * screen until (if ever) the screen plays. Refused or unresolvable: the screen goes and the server is told, as for
     * a refused address.
     */
    private void checkOrigin(HttpSegmentSource http, int id, VideoScreen target, VideoMessage.Play p) {
        Runnable check = () -> {
            try {
                http.authorize();
            } catch (java.io.IOException | SecurityException e) {
                String why = e.toString();
                clientThread.execute(() -> {
                    if (screens.get(id) == target && target.play() == p) refuseOrigin(id, p, why); // not replaced meanwhile
                });
            }
        };
        try {
            originChecks.execute(check);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            refuseOrigin(id, p, "too many origin lookups at once"); // on the client thread already
        }
    }

    /**
     * Client thread: the one way an origin is refused. The screen (with whatever it played) goes, and the server is
     * told only that the origin was refused, the same words whatever the reason: whether a name resolves on the
     * player's network, or where to, is not the server's to learn. The reason is logged here.
     */
    private void refuseOrigin(int id, VideoMessage.Play p, String why) {
        Warn.warn(LOG, "origin", "SneakyAV video: refused origin for screen {}: {}", id, why);
        VideoScreen vs = screens.remove(id);
        stats.remove(id);
        if (vs != null) vs.close();
        send.accept(new VideoMessage.TransportFailed(id, p.transport(), ORIGIN_REFUSED, p.playback()));
    }

    static final String ORIGIN_REFUSED = "origin host refused";

    /** Render thread, after level extraction: level of detail, then upload and convert the frames due now. */
    public void frame(Vec3 camera, Frustum frustum, double fovDeg, int viewportH) {
        if (screens.isEmpty()) return;
        for (VideoScreen s : screens.values()) {
            try {
                s.prepare(camera, frustum, fovDeg, viewportH);
            } catch (Throwable e) { // never out of the render callback; counts towards the screen giving up
                s.gpuError(e);
            }
        }
        if (BATCH_UPLOADS) {
            for (VideoScreen s : screens.values()) s.upload();
            for (VideoScreen s : screens.values()) s.convert();
        } else {
            for (VideoScreen s : screens.values()) {
                s.upload();
                s.convert();
            }
        }
        report();
    }

    /** Quads, from LevelRenderEvents.COLLECT_SUBMITS. */
    public void submit(SubmitNodeCollector collector, PoseStack pose, Vec3 camera) {
        for (VideoScreen s : screens.values()) {
            try {
                s.submit(collector, pose, camera);
            } catch (Throwable e) { // never out of the render callback; counts towards the screen giving up
                s.gpuError(e);
            }
        }
    }

    /** Client tick: acks pushed bytes not acked yet (an abandoned segment's, a dropped screen's) in time. */
    public void tick() {
        VideoMessage.Ack ack = acks.due(System.nanoTime());
        if (ack != null) send.accept(ack);
    }

    /** The connection ended (or a new configuration phase): screens and the push ack count go. */
    public void disconnected() {
        acks.disconnected();
        setEnabled(false);
    }

    /**
     * Another dimension or module off: every screen goes. The push ack count stays: it belongs to the connection, and
     * chunks still on their way for these screens count (the server's MARK starts it again).
     */
    public void clear() {
        screens.values().forEach(VideoScreen::close);
        screens.clear();
        placed.clear();
        stats.clear();
    }

    /** What the screen did over the last report period. */
    private static final class Stats {
        long at = System.nanoTime(), presented, upload, convert, gpuFrames, decoded, decodeNanos;
        boolean joinReported;
        /** The player the counters above are from (a screen starts a new one each time it wakes). */
        StreamPlayer player;
    }

    /** Every few seconds, numbers per screen as core STATUS (the server shows them in /sneakyav status). */
    private void report() {
        long now = System.nanoTime();
        for (Map.Entry<Integer, VideoScreen> e : screens.entrySet()) {
            VideoScreen vs = e.getValue();
            StreamPlayer p = vs.player();
            Stats st = stats.get(e.getKey());
            if (st == null) continue;
            int id = e.getKey();
            var gpu = vs.gpu();
            if (p != null && st.player != p) { // a new player: count from here
                st.player = p;
                st.presented = p.presented.get();
                st.decoded = p.decoded.get();
                st.decodeNanos = p.decodeNanos.get();
            }
            if (p != null && !st.joinReported && p.firstFrameNanos > 0) {
                st.joinReported = true;
                status(id, "join_ms", (p.firstFrameNanos - p.createdNanos) / 1_000_000);
            }
            if (now - st.at < STATUS_EVERY_NANOS) continue;
            double s = (now - st.at) / 1e9;
            if (p != null) {
                long gf = gpu.frames - st.gpuFrames, dec = p.decoded.get() - st.decoded;
                status(id, "presented_fps_x100", (long) ((p.presented.get() - st.presented) / s * 100));
                status(id, "upload_us", gf == 0 ? 0 : (gpu.uploadNanos - st.upload) / gf / 1000);
                status(id, "convert_record_us", gf == 0 ? 0 : (gpu.convertNanos - st.convert) / gf / 1000);
                status(id, "decode_us", dec == 0 ? 0 : (p.decodeNanos.get() - st.decodeNanos) / dec / 1000);
                status(id, "dropped", p.dropped.get());
                status(id, "late", p.late.get());
                status(id, "errors", p.errors.get());
                status(id, "busy", p.busy.get());
                status(id, "decode_paced", p.paced.get()); // units that waited for the decode budget
                if (p.lastError != null) Warn.warn(LOG, "player " + id, "SneakyAV video screen {}: {}", id, p.lastError);
                p.lastError = null;
            } else {
                status(id, "presented_fps_x100", 0);
            }
            String r = p != null && p.segmentRendition != null ? p.segmentRendition : vs.rendition(); // what is decoded
            status(id, "rendition_h", r == null || vs.play() == null ? 0 : vs.play().manifest().renditions().stream()
                    .filter(x -> x.name().equals(r)).findFirst().map(VideoMessage.Rendition::height).orElse(0));
            status(id, "awake", vs.awake() ? 1 : 0);
            status(id, "gpu_errors", vs.gpuErrors);
            status(id, "failed", vs.failed == null ? 0 : 1);
            status(id, "memory_wait", vs.waitingForMemory ? 1 : 0);
            // reserved, not measured: both GPU and dav1d sizes are estimates (Limits.gpuNeeded, Limits.decodeNeeded)
            status(id, "video_reserved_mib", videoMemory.used() >> 20);
            status(id, "push_memory_kib", pushMemory.used() >> 10);
            if (vs.lastGpuError != null) Warn.warn(LOG, "gpu " + id, "SneakyAV video screen {} GPU: {}", id, vs.lastGpuError);
            vs.lastGpuError = null;
            status(id, "clock_rtt_us", clock.bestRttNanos() == Long.MAX_VALUE ? -1 : clock.bestRttNanos() / 1000);
            st.at = now;
            st.upload = gpu.uploadNanos;
            st.convert = gpu.convertNanos;
            st.gpuFrames = gpu.frames;
            if (p != null) {
                st.presented = p.presented.get();
                st.decoded = p.decoded.get();
                st.decodeNanos = p.decodeNanos.get();
            }
        }
    }

    private void status(int screen, String key, long value) {
        sendCore.accept(new CoreMessage.Status(VideoMessage.MODULE, screen, key, value));
    }

}
