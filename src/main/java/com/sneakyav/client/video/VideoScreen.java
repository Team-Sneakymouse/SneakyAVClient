package com.sneakyav.client.video;

import com.mojang.blaze3d.vertex.PoseStack;
import com.sneakyav.client.video.gpu.GpuVideo;
import com.sneakyav.client.video.gpu.MapBindings;
import com.sneakyav.client.video.gpu.MapPicture;
import com.sneakyav.client.video.gpu.VideoParams;
import com.sneakyav.client.video.media.Budget;
import com.sneakyav.client.video.media.FrameBuffer;
import com.sneakyav.client.video.media.HttpSegmentSource;
import com.sneakyav.client.video.media.Limits;
import com.sneakyav.client.video.media.Lod;
import com.sneakyav.client.video.media.PushSource;
import com.sneakyav.client.video.media.StreamPlayer;
import com.sneakyav.protocol.VideoMessage;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * One screen: where it is (SCREEN), what plays on it (PLAY), its GPU targets and its level of detail. Render thread
 * only, apart from the player's own decode thread.
 * <ul>
 *   <li>Maps: one target per map tile, bound to the map ids once the first frame is converted, so item frames, held
 *       maps and the map screen show the video. Players without the mod see the server's map pixels on the same maps.</li>
 *   <li>Quad: one target drawn as a full-bright quad (origin, right, up): any size, mod only.</li>
 * </ul>
 */
final class VideoScreen implements AutoCloseable {
    private static final int FULL_BRIGHT = 0xF000F0;
    /**
     * A screen paused (LOD) this long sleeps: it stops its player (whose thread then frees its frames and decoder and
     * gives that memory back) and frees its GPU textures. Waking reserves both again and starts a new player.
     */
    static final long SLEEP_AFTER_MS = 2000;

    /** Starts the player for the current PLAY; it owns {@code reserved} bytes of {@code memory} until its thread ends. */
    interface PlayerFactory {
        StreamPlayer start(Budget memory, long reserved);
    }

    final VideoMessage.Screen screen;
    private final Vec3 origin, right, up;
    private final GpuVideo gpu;
    /** Level-of-detail state of the current PLAY (a new PLAY starts it fresh). */
    private Lod lod = new Lod();
    private final Consumer<VideoMessage> send;
    private VideoMessage.Play play;
    private List<VideoMessage.Rendition> renditions;
    private PlayerFactory factory;
    private StreamPlayer player;
    private PushSource push;
    private HttpSegmentSource http;
    private volatile String rendition;
    private String lastWant;
    private long lastWantAt;
    /** When the last new picture was made, and what the server was last told of it, and when. */
    private long pictureAt, toldAt;
    private boolean told;
    private int refW, refH, maxW, maxH;
    private Identifier quadTexture;
    private boolean bound;
    /** A quad's new frame went through upload and conversion; its geometry going through then makes a good frame. */
    private boolean quadFresh;
    private FrameBuffer taken;
    private final Budget memory, gpuObjects;
    private final com.sneakyav.client.video.media.WakeLimit wakes;
    /** Texture ids of the targets, from {@link com.sneakyav.client.video.gpu.TextureIds}; given back on sleep. */
    private final List<Identifier> ids = new ArrayList<>();
    /** The playback's token, renewed by TOKEN: a rebuilt screen ({@link #replayable}) starts with the current one. */
    private String token;
    private final int planeSets;
    /** Awake: targets and a player exist; {@link #gpuReserved} bytes of the budget are this screen's (the player holds its own). */
    private boolean awake;
    /**
     * Whether its push source keeps what comes: set by visibility decisions only (visible, or not), not by waking or
     * failing to wake (no room yet, the old player still holding its memory: push has its own budget), and taken over
     * by a screen that replaces this one, however many times, until the next decision.
     */
    boolean acceptPush;
    private long gpuReserved, objectsReserved, pausedSince = -1;
    /** True while the screen wants to play but the budget has no room for it. */
    boolean waitingForMemory;
    /** Set when waking failed (GPU or player) or the GPU kept failing: the screen stays off until the next PLAY. */
    String failed;
    /** GPU errors in a row after which the screen gives up (frees everything, {@link #failed}). */
    static final int GPU_ERRORS_TO_FAIL = 5;
    private int gpuErrorsInARow;
    long gpuErrors;
    String lastGpuError;

    /**
     * @param memory     bytes, shared by every screen (GPU and decoding)
     * @param gpuObjects GPU textures and buffers, shared by every screen (drivers limit their number, not just bytes)
     */
    VideoScreen(VideoMessage.Screen s, int planeSets, Budget memory, Budget gpuObjects,
                com.sneakyav.client.video.media.WakeLimit wakes, Consumer<VideoMessage> send) {
        this.wakes = wakes;
        this.screen = s;
        this.send = send;
        this.memory = memory;
        this.gpuObjects = gpuObjects;
        this.planeSets = planeSets;
        origin = new Vec3(s.x(), s.y(), s.z());
        right = new Vec3(s.rx(), s.ry(), s.rz());
        up = new Vec3(s.ux(), s.uy(), s.uz());
        gpu = new GpuVideo(planeSets);
    }

    VideoMessage.Play play() {
        return play;
    }

    /**
     * Starts (or restarts) playback: the old player is stopped and the GPU side freed before anything new starts; the
     * new player starts when the screen wakes, sized for the feed's largest rendition.
     */
    void play(VideoMessage.Play p, PlayerFactory newFactory, PushSource pushSource, HttpSegmentSource httpSource, boolean accept) {
        endPlay();
        play = p;
        token = p.token();
        factory = newFactory;
        push = pushSource;
        // the source takes the state of the screen this one replaces (the same id: a fallback to push, a redefined
        // screen): one that was taking push keeps what it holds and takes the chunks that come before the next
        // frame's decision; else it holds nothing until a frame finds it visible
        acceptPush = accept;
        if (push != null) push.setAsleep(!acceptPush);
        http = httpSource;
        rendition = null;
        lastWant = null;
        told = false; // the server knows nothing of the new playback
        failed = null;
        gpuErrorsInARow = 0;
        quadFresh = false;
        lod = new Lod(); // nothing of the last feed's renditions or hysteresis carries over
        pausedSince = -1;
        renditions = p.manifest().renditions().stream().sorted(Comparator.comparingInt(VideoMessage.Rendition::height)).toList();
        VideoMessage.Rendition top = renditions.getLast();
        refW = top.width();
        refH = top.height();
        // the player refuses pictures larger than these, so they bound what this screen can allocate
        maxW = renditions.stream().mapToInt(VideoMessage.Rendition::width).max().orElseThrow();
        maxH = renditions.stream().mapToInt(VideoMessage.Rendition::height).max().orElseThrow();
    }

    private boolean mapScreen() {
        List<Integer> maps = screen.mapIds();
        return screen.kind() == VideoMessage.KIND_MAPS && !maps.isEmpty() && maps.size() == screen.cols() * screen.rows();
    }

    /**
     * All or nothing: reserves GPU and decode memory and GPU objects, makes the targets, starts the player; undoes it
     * all on failure. Every step hands what it made to the next owner only once it succeeded (GpuVideo owns finished
     * targets, the player its buffers and decoder), so a failure, Errors included, frees exactly what was made.
     */
    private void wake() {
        if (failed != null || factory == null) return;
        int targets = mapScreen() ? screen.mapIds().size() : 1;
        // a picture on part of its maps: their textures cover the rest of them too
        int tile = MapPicture.partial(screen) ? new MapPicture(screen, refW, refH).tile : 0;
        long gpuBytes = tile == 0 ? Limits.gpuNeeded(refW, refH, maxW, maxH, planeSets, targets)
                : Limits.gpuNeeded(screen.cols() * tile, screen.rows() * tile, maxW, maxH, planeSets, targets);
        long decodeBytes = Limits.decodeNeeded(maxW, maxH, StreamPlayer.BUFFERS);
        long objects = GpuVideo.objects(targets, planeSets);
        if (!com.sneakyav.client.video.gpu.TextureIds.available(targets)) {
            waitingForMemory = true;
            return;
        }
        if (!gpuObjects.tryReserve(objects)) {
            waitingForMemory = true;
            return;
        }
        if (!memory.tryReserve(gpuBytes + decodeBytes)) {
            gpuObjects.release(objects);
            waitingForMemory = true;
            return;
        }
        waitingForMemory = false;
        // a build is counted only once there is room for it: waiting for memory costs no wake
        if (!wakes.allow(screen.id(), System.nanoTime())) { // rebuilt too often: later
            memory.release(gpuBytes + decodeBytes);
            gpuObjects.release(objects);
            return;
        }
        try {
            makeTargets();
        } catch (Throwable e) {
            gpu.close();
            giveIds();
            memory.release(gpuBytes + decodeBytes);
            gpuObjects.release(objects);
            wakes.refund(screen.id()); // nothing was built
            gpuErrors++;
            fail("GPU textures: " + e);
            return;
        }
        try {
            player = factory.start(memory, decodeBytes); // the player gives decodeBytes back when its thread ends
        } catch (Throwable e) {
            memory.release(decodeBytes);
            gpu.close();
            giveIds();
            memory.release(gpuBytes);
            gpuObjects.release(objects);
            wakes.refund(screen.id()); // nothing was built
            gpuErrors++;
            fail("player: " + e);
            return;
        }
        gpuReserved = gpuBytes;
        objectsReserved = objects;
        awake = true;
        acceptPush = true;
        if (push != null) push.setAsleep(false);
        bound = false;
    }

    private void makeTargets() {
        if (mapScreen()) {
            List<Integer> maps = screen.mapIds();
            int cols = screen.cols(), rows = screen.rows();
            MapPicture picture = MapPicture.partial(screen) ? new MapPicture(screen, refW, refH) : null;
            for (int i = 0; i < maps.size(); i++) {
                Identifier id = takeId();
                int c = i % cols, r = i / cols;
                if (picture != null) {
                    gpu.addTarget(id, picture.tile, picture.part(c, r));
                    continue;
                }
                // edges at k * size / count: the tiles cover the whole picture, the remainder spread over them
                int x0 = c * refW / cols, x1 = (c + 1) * refW / cols, y0 = r * refH / rows, y1 = (r + 1) * refH / rows;
                gpu.addTarget(id, x0, y0, x1 - x0, y1 - y0);
            }
        } else {
            quadTexture = takeId();
            gpu.addTarget(quadTexture, 0, 0, refW, refH);
        }
    }

    private Identifier takeId() {
        Identifier id = com.sneakyav.client.video.gpu.TextureIds.take();
        ids.add(id);
        return id;
    }

    /** After the targets' textures were released: their ids go back to the pool. */
    private void giveIds() {
        ids.forEach(com.sneakyav.client.video.gpu.TextureIds::give);
        ids.clear();
        quadTexture = null;
    }

    /** The screen stays off until the next PLAY (the error that led here was counted where it happened). */
    private void fail(String why) {
        failed = why;
        lastGpuError = why;
        rendition = null;
    }

    /** Stops the player and frees the targets and plane textures; the maps show their own pixels again. */
    private void sleep() {
        stopPlayer();
        acceptPush = false;
        if (push != null) push.setAsleep(true); // its buffers go back to the shared budget now
        if (!awake) return;
        unbindMaps();
        bound = false;
        gpu.close();
        giveIds();
        memory.release(gpuReserved);
        gpuObjects.release(objectsReserved);
        gpuReserved = objectsReserved = 0;
        awake = false;
    }

    boolean awake() {
        return awake;
    }

    PushSource push() {
        return push;
    }

    /** Hands the push source over (it is no longer this screen's: close() won't close it). */
    PushSource takePush() {
        PushSource p = push;
        push = null;
        return p;
    }

    HttpSegmentSource http() {
        return http;
    }

    /** TOKEN: the origin's new token for this playback. Throws SecurityException if the origin refuses it. */
    void setToken(String t) {
        if (http != null) http.setToken(t);
        token = t;
    }

    /** The playback as it would start now (with the current token), or null. */
    VideoMessage.Play replayable() {
        VideoMessage.Play p = play;
        return p == null ? null : new VideoMessage.Play(p.screen(), p.manifest(), p.transport(), p.host(), p.port(), p.path(),
                token, p.startServerNanos(), p.audio(), p.playback());
    }

    StreamPlayer player() {
        return player;
    }

    String rendition() {
        return rendition;
    }

    /** Level of detail from the camera, then takes the frame due now (if a new one is ready). */
    void prepare(Vec3 cam, Frustum frustum, double fovDeg, int viewportH) {
        if (play == null) return;
        Vec3 centre = origin.add(right.scale(0.5)).add(up.scale(0.5));
        double dist = cam.distanceTo(centre);
        AABB box = bounds(origin, right, up).inflate(0.1);
        boolean visible = frustum == null || frustum.isVisible(box);
        double px = Lod.projectedPx(up.length(), dist, fovDeg, viewportH);
        long now = System.currentTimeMillis();
        String r = lod.choose(renditions, px, dist, visible, now);
        boolean wanted = r != null; // the visibility decision (in view and near enough), whatever waking does next
        if (r == null) {
            if (pausedSince < 0) pausedSince = now;
            if (awake && now - pausedSince >= SLEEP_AFTER_MS) sleep();
        } else {
            pausedSince = -1;
            if (!awake) wake();
            if (!awake) r = null; // no room in the memory budget: stay paused until there is
        }
        // push follows what is visible, not whether it could wake: a visible screen waiting for room keeps its
        // segments; one not visible and not playing holds none (an inherited source too)
        acceptPush = wanted || awake; // an awake screen pausing keeps them until it sleeps (sleep() ends this)
        if (push != null) push.setAsleep(!acceptPush);
        rendition = r;
        String want = rendition == null ? "" : rendition;
        // WANT drives push only: an HTTP screen fetches what it wants itself, and a WANT of it still on its way
        // could otherwise start push for the screen before its push source is ready
        if (push != null && wantDue(want, lastWant, lastWantAt, now)) {
            lastWant = want;
            lastWantAt = now;
            send.accept(new VideoMessage.Want(screen.id(), want));
        }
        if (bound && play.manifest().live() && now - pictureAt > STALE_MS) {
            // a live picture never stands still for that long: it doesn't come any more, so the maps show again
            unbindMaps();
            bound = false;
        }
        boolean shows = bound && rendition != null;
        if (push != null && showingDue(shows, told, toldAt, now)) {
            told = shows;
            toldAt = now;
            send.accept(new VideoMessage.Showing(screen.id(), play.playback(), shows));
        }
        if (player != null) taken = player.take();
    }

    /** How often the current WANT is sent again unchanged: the server may have dropped one (its rate limit). */
    static final long WANT_REPEAT_MS = 2000;

    /** Whether to send [want] now: when it changed, and again every [WANT_REPEAT_MS] (the server ignores a repeat). */
    static boolean wantDue(String want, String last, long lastAt, long now) {
        return !want.equals(last) || now - lastAt >= WANT_REPEAT_MS;
    }

    /** A live picture this old isn't shown any more. */
    static final long STALE_MS = 1500;

    /** Whether to say [shows] now: when it changed, and while it does again every {@link VideoMessage#SHOWING_EVERY_MS}. */
    static boolean showingDue(boolean shows, boolean told, long toldAt, long now) {
        return shows != told || shows && now - toldAt >= VideoMessage.SHOWING_EVERY_MS;
    }

    /** The box around all four corners (two opposite ones miss parts of a rotated or tilted screen). */
    static AABB bounds(Vec3 origin, Vec3 right, Vec3 up) {
        Vec3[] c = {origin, origin.add(right), origin.add(up), origin.add(right).add(up)};
        double x0 = c[0].x, y0 = c[0].y, z0 = c[0].z, x1 = x0, y1 = y0, z1 = z0;
        for (Vec3 v : c) {
            x0 = Math.min(x0, v.x);
            y0 = Math.min(y0, v.y);
            z0 = Math.min(z0, v.z);
            x1 = Math.max(x1, v.x);
            y1 = Math.max(y1, v.y);
            z1 = Math.max(z1, v.z);
        }
        return new AABB(x0, y0, z0, x1, y1, z1);
    }

    void upload() {
        FrameBuffer f = taken;
        if (f == null) return;
        taken = null;
        StreamPlayer owner = player;
        Throwable error = null;
        try {
            gpu.upload(f);
        } catch (Throwable e) { // a bad frame must never take the render thread down
            error = e;
        } finally {
            owner.release(f); // back to its player before anything else (gpuError may stop that player)
        }
        if (error != null) gpuError(error);
    }

    void convert() {
        if (!awake) return;
        boolean converted;
        try {
            converted = gpu.convert(refW, refH);
        } catch (Throwable e) {
            gpuError(e);
            return;
        }
        // a good frame: a new picture uploaded and converted, and for a quad its geometry through too (submit). Drawing
        // the old texture again proves nothing
        if (converted) {
            pictureAt = System.currentTimeMillis();
            if (mapScreen()) gpuErrorsInARow = 0;
            else quadFresh = true;
        }
        if (!converted || bound) return;
        bound = true; // first frame is in the targets: from now on the maps show video
        if (mapScreen()) {
            List<Integer> maps = screen.mapIds();
            for (int i = 0; i < maps.size(); i++) MapBindings.bind(maps.get(i), gpu.targets().get(i).id);
        }
    }

    /** Takes this screen's textures off its maps (only where they are still this screen's). */
    private void unbindMaps() {
        if (!mapScreen()) return;
        List<Integer> maps = screen.mapIds();
        List<GpuVideo.Target> ts = gpu.targets();
        for (int i = 0; i < Math.min(maps.size(), ts.size()); i++) MapBindings.unbind(maps.get(i), ts.get(i).id);
    }

    /** Quads only, from LevelRenderEvents.COLLECT_SUBMITS. */
    void submit(SubmitNodeCollector collector, PoseStack pose, Vec3 camera) {
        if (quadTexture == null || !bound) return;
        pose.pushPose();
        try {
            pose.translate(origin.x - camera.x, origin.y - camera.y, origin.z - camera.z);
            float rx = (float) right.x, ry = (float) right.y, rz = (float) right.z;
            float ux = (float) up.x, uy = (float) up.y, uz = (float) up.z;
            // the geometry is written later, while the level renders: its errors are caught there, and only a quad
            // with a new frame that got through counts as a good frame
            collector.submitCustomGeometry(pose, RenderTypes.text(quadTexture), (p, buf) -> {
                try {
                    buf.addVertex(p, 0, 0, 0).setColor(-1).setUv(0, 1).setLight(FULL_BRIGHT);
                    buf.addVertex(p, rx, ry, rz).setColor(-1).setUv(1, 1).setLight(FULL_BRIGHT);
                    buf.addVertex(p, rx + ux, ry + uy, rz + uz).setColor(-1).setUv(1, 0).setLight(FULL_BRIGHT);
                    buf.addVertex(p, ux, uy, uz).setColor(-1).setUv(0, 0).setLight(FULL_BRIGHT);
                    if (quadFresh) {
                        quadFresh = false;
                        gpuErrorsInARow = 0;
                    }
                } catch (Throwable e) {
                    gpuError(e);
                }
            });
        } finally {
            pose.popPose(); // the level renderer's pose stack stays balanced whatever happens
        }
    }

    GpuVideo gpu() {
        return gpu;
    }

    /**
     * A failed prepare, upload, conversion or submit; after {@link #GPU_ERRORS_TO_FAIL} in a row the screen gives up and
     * frees it all.
     */
    void gpuError(Throwable e) {
        gpuErrors++;
        lastGpuError = e.toString();
        if (++gpuErrorsInARow >= GPU_ERRORS_TO_FAIL) {
            sleep();
            fail(GPU_ERRORS_TO_FAIL + " GPU errors in a row, last: " + e);
        }
    }

    /** Gives back the frame it holds, then stops the player (which frees the rest itself, without waiting here). */
    private void stopPlayer() {
        if (taken != null && player != null) player.release(taken);
        taken = null;
        if (player != null) player.close();
        player = null;
    }

    /** The playback ends: its player and sources go, and the GPU side with them. */
    private void endPlay() {
        sleep(); // stops the player too
        if (push != null) push.close();
        push = null;
        http = null;
        factory = null;
    }

    @Override
    public void close() {
        endPlay();
    }
}
