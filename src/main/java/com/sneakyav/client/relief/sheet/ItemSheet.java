package com.sneakyav.client.relief.sheet;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import com.sneakyav.client.relief.FreedMemory;
import com.sneakyav.client.relief.ItemModels;
import com.sneakyav.client.relief.ItemTextures;
import com.sneakyav.client.relief.PackedQuads;
import com.sneakyav.client.relief.Places;
import com.sneakyav.client.relief.SpriteImages;
import com.sneakyav.client.relief.sheet.mixin.AnimationStateAccessor;
import com.sneakyav.client.relief.sheet.mixin.TextureAtlasAccessor;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.util.Mth;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The items' texture sheet with only the textures that have been seen. Minecraft puts all of them on it, and every frame of
 * the moving ones beside it, which with LoM's packs is 1.5 GB of graphics memory for 14,000 textures of which a
 * player sees a few hundred. Here one comes onto the sheet when an item that has it is first drawn, a moment
 * later if it is large. When the sheet is full it is made again between two frames, without what nobody has seen for some
 * time, and larger if that isn't enough. The frames of moving textures are there only while somebody sees them.
 *
 * <p>Models are made for the place that Minecraft gives each texture, on a sheet that is never made;
 * {@link PackedQuads} asks here for the real place when a model is drawn. ModelEngine's textures, which Minecraft has on
 * the blocks' sheet, are here too. 26.4 only. Render thread, unless something else is said.
 */
public final class ItemSheet {
    /** Off with -Dsneakyav.sheet=vanilla, to compare. */
    public static final boolean ON = SpriteImages.ON && ItemModels.ON && !"vanilla".equals(System.getProperty("sneakyav.sheet"));
    /** The sheet models are made for can have any size, as nobody makes it: no pack is too large for a graphics card. */
    public static final int LARGEST_PLANNED = 1 << 16;

    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");
    private static final int[][] SIZES = {{2048, 2048}, {4096, 2048}, {4096, 4096}, {8192, 4096}, {8192, 8192}, {16384, 8192}, {16384, 16384}};
    /** A sheet made again has this much room left. */
    private static final double FULL = 0.7;
    /** Milliseconds unseen after which a texture may go when room is needed, tried in this order. */
    private static final long[] UNSEEN = {300_000, 60_000, 5_000};
    /** Milliseconds unseen after which a texture stops moving, and after which its frames go. */
    private static final long STILL = 1_000, FRAMES = 20_000;
    /** Milliseconds that whatever has drawn an item before its picture came is told to draw it again. */
    private static final long AGAIN = 500;
    /** Pictures of up to this many pixels are read at once, but for no longer than this many nanoseconds in a tick. */
    private static final int QUICK = 128 * 128;
    private static final long QUICK_TIME = 4_000_000;
    /** Milliseconds until nothing can be drawing with an old sheet any more. */
    private static final long OLD = 1_000;
    /** Milliseconds before a texture that there was no room for is tried again. */
    private static final long REFUSED = 5_000;

    private static final Comparator<Slot> TALLEST = Comparator.comparingInt((Slot slot) -> -slot.fullHeight()).thenComparingInt(slot -> -slot.fullWidth());
    /** To draw with, to draw on and to copy both ways. */
    private static final int USAGE = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;

    private static final ExecutorService READERS = readers();
    /** Held while textures move, and by whoever reads where they are. */
    private static final Object MOVING = new Object();
    private static volatile int generation;
    /** Milliseconds, as of this tick. Any thread. */
    private static volatile long now = System.nanoTime() / 1_000_000;

    /** The one in use. */
    private static ItemSheet live;

    private final TextureAtlas atlas;
    private final TextureAtlasAccessor access;
    private final List<Slot> there = new ArrayList<>();
    private final Queue<Slot.Read> reads = new ConcurrentLinkedQueue<>();
    private final ArrayDeque<Old> old = new ArrayDeque<>();
    /** Held for reading by whoever reads a picture: Minecraft frees them all when it lets go of the sheet. */
    private final ReadWriteLock pictures = new ReentrantReadWriteLock();
    private volatile boolean closed;
    private int width, height;
    private Shelves shelves;
    private long quick;
    /** Read, but the sheet has no room until it is made again. */
    private final List<Slot.Read> waiting = new ArrayList<>();
    /** How many of {@link #SIZES} the graphics card can make. */
    private int sizes;
    /** As often as Minecraft has moved its textures on. */
    private long ticks;

    /** With a view of each size of it, as Minecraft has them. */
    private record Made(TextureResources texture, GpuTextureView[] views) {
    }

    private record Old(Made sheet, long since) {
        void close() {
            for (GpuTextureView view : sheet.views) view.close();
            sheet.texture.close();
        }
    }

    static {
        if (ON) Places.NOW.places = new Now();
    }

    /** What models ask: the sheet in use can change. Any thread. */
    private static final class Now implements Places {
        @Override
        public int generation() {
            return generation;
        }

        @Override
        public boolean moves(TextureAtlasSprite sprite) {
            return sprite.atlasLocation().equals(TextureAtlas.LOCATION_ITEMS);
        }

        @Override
        public boolean place(BakedQuad[] quads) {
            // first all that are missing: one that comes can move the others
            if (RenderSystem.isOnRenderThread()) {
                for (BakedQuad quad : quads) {
                    Slot slot = slot(quad.materialInfo().sprite());
                    if (slot != null && slot.state != Slot.State.THERE) slot.sheet.show(slot);
                }
            }
            synchronized (MOVING) {
                return point(quads);
            }
        }

        private static boolean point(BakedQuad[] quads) {
            boolean all = true;
            for (int i = 0; i < quads.length; i++) {
                BakedQuad quad = quads[i];
                Slot slot = slot(quad.materialInfo().sprite());
                if (slot == null) continue;
                all &= slot.state == Slot.State.THERE;
                quads[i] = new BakedQuad(quad.position0(), quad.position1(), quad.position2(), quad.position3(),
                        place(slot, quad.packedUV0()), place(slot, quad.packedUV1()), place(slot, quad.packedUV2()), place(slot, quad.packedUV3()),
                        quad.direction(), quad.materialInfo());
            }
            return all;
        }

        private static long place(Slot slot, long uv) {
            if (slot.state != Slot.State.THERE) return UVPair.pack(0, 0); // a clear corner
            return UVPair.pack(slot.u(UVPair.unpackU(uv)), slot.v(UVPair.unpackV(uv)));
        }
    }

    private static ExecutorService readers() {
        ThreadPoolExecutor readers = new ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                task -> Thread.ofPlatform().daemon().priority(Thread.NORM_PRIORITY - 1).name("SneakyAV item textures").unstarted(task));
        readers.allowCoreThreadTimeOut(true);
        return readers;
    }

    private static Slot slot(TextureAtlasSprite sprite) {
        return ((Slot.Holder) sprite).sneakyavclient$slot();
    }

    /** In place of what Minecraft does with the items' sheet once it knows all textures. */
    public static void upload(TextureAtlas atlas, SpriteLoader.Preparations planned) {
        atlas.clearTextureData();
        live = new ItemSheet(atlas, planned);
    }

    private ItemSheet(TextureAtlas atlas, SpriteLoader.Preparations planned) {
        this.atlas = atlas;
        access = (TextureAtlasAccessor) atlas;
        access.sneakyavclient$names(Map.copyOf(planned.regions()));
        access.sneakyavclient$sprites(List.copyOf(planned.regions().values()));
        access.sneakyavclient$missing(planned.missing());
        int largest = atlas.maxSupportedTextureSize();
        while (sizes < SIZES.length && SIZES[sizes][0] <= largest && SIZES[sizes][1] <= largest) sizes++;
        use(make(SIZES[0]), SIZES[0], new Shelves(SIZES[0][0], SIZES[0][1]));
        shelves.put(1, 1); // stays clear, for what isn't there yet
        for (TextureAtlasSprite sprite : planned.regions().values()) {
            Slot slot = new Slot(this, sprite, planned.width(), planned.height());
            ((Slot.Holder) sprite).sneakyavclient$slot(slot);
            away(slot);
        }
        generation++;
        show(slot(planned.missing()));
        FreedMemory.loaded(atlas.location(), () -> PlannedSprites.done(planned.regions().values()));
    }

    /** Minecraft lets go of the sheet of {@code atlas}. */
    public static void clear(TextureAtlas atlas) {
        ItemSheet sheet = live;
        if (sheet == null || sheet.atlas != atlas) return;
        live = null;
        sheet.close();
    }

    private void close() {
        closed = true;
        pictures.writeLock().lock(); // until the last picture is read; no more are begun
        pictures.writeLock().unlock();
        access.sneakyavclient$animations(List.of());
        there.forEach(this::stop);
        there.clear();
        old.forEach(Old::close);
        old.clear();
        for (Slot.Read read; (read = reads.poll()) != null; ) read.close();
        waiting.forEach(Slot.Read::close);
        waiting.clear();
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    /** {@code model} is about to be drawn by whoever has {@code output}. */
    public static void show(List<BakedQuad> model, ItemStackRenderState output) {
        if (!(model instanceof PackedQuads quads)) return;
        for (BakedQuad.MaterialInfo material : quads.materials()) {
            Slot slot = slot(material.sprite());
            if (slot == null) continue;
            slot.sheet.show(slot);
            // icons are drawn once and kept: not before they are complete
            if (slot.state != Slot.State.THERE || now - slot.came < AGAIN) output.setAnimated();
        }
    }

    /** Somebody asks where {@code slot} is. Any thread. */
    public static void asked(Slot slot) {
        if (slot != null && RenderSystem.isOnRenderThread()) slot.sheet.show(slot);
    }

    private void show(Slot slot) {
        slot.seen = now;
        if (closed) return;
        if (!reads.isEmpty() && mayWrite()) arrive();
        if (slot.reading || slot.broken || slot.state == Slot.State.THERE && (!slot.animated() || slot.still || slot.frames != null)) return;
        if (slot.state != Slot.State.THERE && now - slot.refused < REFUSED) return;
        slot.reading = true;
        if (slot.state != Slot.State.THERE) slot.state = Slot.State.COMING;
        NativeImage picture = ItemTextures.image(slot.sprite.contents());
        if ((long) picture.getWidth() * picture.getHeight() <= QUICK && quick < QUICK_TIME && mayWrite()) {
            long start = System.nanoTime();
            arrive(read(slot));
            quick += System.nanoTime() - start;
        } else {
            READERS.execute(() -> {
                pictures.readLock().lock();
                try {
                    reads.add(!closed && now - slot.seen < UNSEEN[2] ? read(slot) : new Slot.Read(slot, null, null));
                } finally {
                    pictures.readLock().unlock();
                }
                if (closed) for (Slot.Read read; (read = reads.poll()) != null; ) read.close();
            });
        }
    }

    /** Reads the picture from its pack, and makes what goes on the sheet from it. Any thread, one at a time for each. */
    private static Slot.Read read(Slot slot) {
        try {
            SpriteContents contents = slot.sprite.contents();
            if (!slot.sized) {
                slot.sized = true;
                ItemTextures.shrink(contents);
            }
            NativeImage picture = ItemTextures.image(contents);
            picture.getPointer(); // reads it
            return new Slot.Read(slot, slot.state == Slot.State.THERE ? null : framed(picture, contents.width(), contents.height(), slot.padding), null);
        } catch (Throwable e) {
            return new Slot.Read(slot, null, e);
        }
    }

    /** The top left {@code width} x {@code height} of {@code picture}, with its edge drawn out by {@code padding}. */
    private static NativeImage framed(NativeImage picture, int width, int height, int padding) {
        int from = picture.getWidth(), across = width + 2 * padding, down = height + 2 * padding;
        NativeImage framed = new NativeImage(NativeImage.Format.RGBA, across, down, false);
        try {
            IntBuffer in = MemoryUtil.memIntBuffer(picture.getPointer(), from * picture.getHeight()), out = MemoryUtil.memIntBuffer(framed.getPointer(), across * down);
            for (int y = 0; y < down; y++) {
                int row = Math.clamp(y - padding, 0, height - 1) * from;
                for (int x = 0; x < across; x++) out.put(y * across + x, in.get(row + Math.clamp(x - padding, 0, width - 1)));
            }
            return framed;
        } catch (RuntimeException e) {
            framed.close();
            throw e;
        }
    }

    /** Puts what has been read on the sheet. */
    private void arrive() {
        for (Slot.Read read; (read = reads.poll()) != null; ) arrive(read);
    }

    private void arrive(Slot.Read read) {
        Slot slot = read.slot();
        if (read.error() == null && read.first() != null && slot.state != Slot.State.THERE) {
            Shelves.Place place = shelves.put(slot.fullWidth(), slot.fullHeight());
            if (place == null && !possible(slot)) {
                slot.broken = true;
                LOG.warn("The texture {} is too large for the graphics card", slot.sprite.contents().name());
                arrived(new Slot.Read(slot, null, null));
                read.close();
                return;
            }
            if (place == null) { // what is being drawn just now counts on everything staying where it is
                waiting.add(read);
                return;
            }
            move(slot, place);
        }
        arrived(read);
    }

    /** Whether it would fit on the largest sheet if nothing else were there. */
    private boolean possible(Slot slot) {
        int[] largest = SIZES[sizes - 1];
        Shelves empty = new Shelves(largest[0], largest[1]);
        empty.put(1, 1);
        return empty.fits(slot.fullWidth(), slot.fullHeight());
    }

    /** It has its place, unless it was given up. */
    private void arrived(Slot.Read read) {
        Slot slot = read.slot();
        slot.reading = false;
        SpriteContents contents = slot.sprite.contents();
        try {
            if (read.error() != null) throw read.error();
            if (slot.state != Slot.State.THERE) {
                if (read.first() == null) {
                    slot.state = Slot.State.AWAY;
                    return;
                }
                read.first().writeToGpuTexture(encoder(), texture(), 0, 0, slot.atX, slot.atY);
                slot.state = Slot.State.THERE;
                slot.came = now;
                there.add(slot);
            }
            if (slot.animated() && !slot.still && slot.frames == null && now - slot.seen < FRAMES) start(slot);
        } catch (Throwable e) {
            slot.broken = true;
            if (slot.state != Slot.State.THERE) away(slot);
            LOG.warn("Couldn't show the texture {}", contents.name(), e);
        } finally {
            read.close();
            SpriteImages.release(contents);
        }
    }

    private void move(Slot slot, Shelves.Place place) {
        slot.atX = place.x();
        slot.atY = place.y();
        ((Slot.Holder) slot.sprite).sneakyavclient$move(slot.atX, slot.atY, slot.padding, slot.nowWidth(), slot.nowHeight(), width, height);
    }

    private void away(Slot slot) {
        slot.state = Slot.State.AWAY;
        ((Slot.Holder) slot.sprite).sneakyavclient$move(0, 0, 0, 1, 1, width, height);
    }

    /** Makes the sheet again with room for all that wait. Only between two frames: textures move. */
    private void makeRoom() {
        waiting.removeIf(read -> {
            if (now - read.slot().seen < UNSEEN[2]) return false;
            arrived(new Slot.Read(read.slot(), null, null));
            read.close();
            return true;
        });
        if (waiting.isEmpty()) return;
        List<Slot> come = waiting.stream().map(Slot.Read::slot).sorted(TALLEST).toList();
        boolean room = false;
        for (int unseen = 0; unseen < UNSEEN.length && !room; unseen++) {
            for (int size = 0; size < sizes && !room; size++) room = again(SIZES[size], UNSEEN[unseen], come, size == sizes - 1 ? 1 : FULL, false);
        }
        if (!room) again(SIZES[sizes - 1], UNSEEN[2], come, 1, true); // for as many as possible
        for (Slot.Read read : waiting) {
            Slot slot = read.slot();
            if (slot.placed) {
                arrived(read);
            } else {
                slot.refused = now;
                LOG.warn("No room for the texture {} with {} others", slot.sprite.contents().name(), there.size());
                arrived(new Slot.Read(slot, null, null));
                read.close();
            }
            slot.placed = false;
        }
        waiting.clear();
    }

    /**
     * Makes the sheet again, {@code size} large, without what hasn't been seen for {@code unseen} milliseconds and with places for {@code come}.
     *
     * @param some also if not all of {@code come} fit
     * @return false if nothing has changed
     */
    private boolean again(int[] size, long unseen, List<Slot> come, double full, boolean some) {
        List<Slot> stay = there.stream().filter(slot -> now - slot.seen < unseen).sorted(TALLEST).toList();
        long pixels = 0;
        for (Slot slot : stay) pixels += (long) slot.fullWidth() * slot.fullHeight();
        if (!some) for (Slot slot : come) pixels += (long) slot.fullWidth() * slot.fullHeight();
        if (pixels > full * size[0] * size[1]) return false;
        Shelves planned = new Shelves(size[0], size[1]);
        planned.put(1, 1);
        Map<Slot, Shelves.Place> places = new LinkedHashMap<>();
        for (Slot slot : stay) {
            Shelves.Place place = planned.put(slot.fullWidth(), slot.fullHeight());
            if (place == null) return false;
            places.put(slot, place);
        }
        for (Slot slot : come) {
            Shelves.Place place = planned.put(slot.fullWidth(), slot.fullHeight());
            if (place != null) places.put(slot, place);
            else if (!some) return false;
        }
        if (places.size() == stay.size()) return false;

        TextureResources before = access.sneakyavclient$texture();
        Made made = null;
        try {
            made = make(size);
            for (Slot slot : stay) {
                Shelves.Place place = places.get(slot);
                encoder().copyTextureToTexture(before.texture(), made.texture.texture(), 0, place.x(), place.y(), slot.atX, slot.atY, slot.fullWidth(), slot.fullHeight());
            }
        } catch (RuntimeException | OutOfMemoryError e) { // no room for both on the graphics card: go on with the one there is
            LOG.warn("Couldn't make a sheet of {}x{} for item textures", size[0], size[1], e);
            if (made != null) old.add(new Old(made, now));
            if (sizes > 1 && size == SIZES[sizes - 1]) sizes--;
            return false;
        }
        old.add(new Old(new Made(before, access.sneakyavclient$views()), now));
        Set<Slot> gone = new HashSet<>(there);
        stay.forEach(gone::remove);
        there.clear();
        there.addAll(stay);
        gone.forEach(this::stop);
        synchronized (MOVING) {
            use(made, size, planned);
            gone.forEach(this::away);
            places.forEach(this::move);
            generation++;
        }
        for (Slot slot : come) slot.placed = places.containsKey(slot);
        for (Slot slot : stay) {
            if (slot.framesInfo == null) continue;
            try {
                info(slot);
            } catch (RuntimeException | OutOfMemoryError e) {
                LOG.warn("Couldn't move the texture {}", slot.sprite.contents().name(), e);
                stop(slot); // starts again when it is seen
            }
        }
        LOG.info("Item textures: {} of {} on a sheet of {}x{}", places.size(), access.sneakyavclient$sprites().size(), width, height);
        return true;
    }

    /** A new, clear sheet. Leaves nothing behind if it can't be made. */
    private Made make(int[] size) {
        GpuDevice device = RenderSystem.getDevice();
        GpuTexture texture = device.createTexture(() -> "SneakyAV items", USAGE, GpuFormat.RGBA8_UNORM, size[0], size[1], 1, 1);
        GpuTextureView view = null, level = null;
        try {
            view = device.createTextureView(texture);
            level = device.createTextureView(texture, 0, 1);
            encoder().clearColorTexture(texture, new Vector4f());
            return new Made(new TextureResources(texture, view, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)), new GpuTextureView[] {level});
        } catch (RuntimeException | OutOfMemoryError e) {
            if (level != null) level.close();
            if (view != null) view.close();
            texture.close();
            throw e;
        }
    }

    /** Makes it the one that Minecraft draws items with. */
    private void use(Made made, int[] size, Shelves shelves) {
        this.shelves = shelves;
        width = size[0];
        height = size[1];
        access.sneakyavclient$texture(made.texture);
        access.sneakyavclient$views(made.views);
        access.sneakyavclient$width(width);
        access.sneakyavclient$height(height);
        access.sneakyavclient$maxMipLevel(0);
        access.sneakyavclient$mipLevels(1);
        access.sneakyavclient$textures().registerProvider(atlas.location(), new ExternalTextureProvider(made.texture));
        ShaderPacks.use(atlas, made.texture.texture(), width, height);
    }

    private GpuTexture texture() {
        return access.sneakyavclient$texture().texture();
    }

    private static CommandEncoder encoder() {
        return RenderSystem.getDevice().createCommandEncoder();
    }

    private static boolean mayWrite() {
        return !(encoder() instanceof FrontendCommandEncoder encoder && encoder.isInRenderPass());
    }

    private static int infoSize() {
        return Mth.roundToward(SpriteContents.UBO_SIZE, RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment());
    }

    /** Makes the frames of a moving texture. */
    private void start(Slot slot) {
        try {
            info(slot);
            slot.frames = slot.sprite.contents().createAnimationState(slot.framesInfo.slice(0, infoSize()), infoSize());
            slot.tick = -1;
        } catch (RuntimeException | OutOfMemoryError e) {
            slot.still = true;
            LOG.warn("The texture {} can't move", slot.sprite.contents().name(), e);
        } finally {
            if (slot.frames == null) stop(slot);
        }
    }

    /** Tells the graphics card where the frames go. */
    private void info(Slot slot) {
        int size = infoSize();
        ByteBuffer info = MemoryUtil.memCalloc(size);
        try {
            slot.sprite.uploadSpriteUbo(info, 0, 0, width, height, size);
            if (slot.framesInfo == null) {
                slot.framesInfo = RenderSystem.getDevice().createBuffer(() -> "SneakyAV item texture", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, info);
            } else {
                encoder().writeToBuffer(slot.framesInfo.slice(0, size), info);
            }
        } finally {
            MemoryUtil.memFree(info);
        }
    }

    private void stop(Slot slot) {
        if (slot.frames != null) slot.frames.close();
        if (slot.framesInfo != null) slot.framesInfo.close();
        slot.frames = null;
        slot.framesInfo = null;
    }

    /**
     * Minecraft is about to show the next frame of all moving textures of {@code atlas}. Those of the items go on here, if
     * somebody sees them, and Minecraft finds none: other mods expect what they noted about each when Minecraft made it.
     */
    public static void frames(TextureAtlas atlas) {
        ItemSheet sheet = live;
        if (sheet != null && sheet.atlas == atlas) sheet.frames();
    }

    private void frames() {
        ticks++;
        boolean go = SodiumExtra.moving();
        List<SpriteContents.AnimationState> moving = new ArrayList<>();
        for (Slot slot : there) {
            if (slot.frames == null || now - slot.seen > STILL || !go && slot.tick >= 0) continue; // the first one is always shown
            if (!go) first(slot);
            else if (slot.tick == ticks - 1) next(slot);
            else catchUp(slot);
            slot.tick = go ? ticks : 0;
            moving.add(slot.frames);
        }
        if (moving.isEmpty()) return;
        access.sneakyavclient$animations(moving);
        try {
            access.sneakyavclient$draw();
        } finally {
            access.sneakyavclient$animations(List.of());
        }
    }

    /** To the next frame. Sodium draws only those of textures that were asked for since the last one. */
    private void next(Slot slot) {
        atlas.getSprite(slot.sprite.contents().name());
        slot.frames.tick();
    }

    private AnimationStateAccessor first(Slot slot) {
        AnimationStateAccessor frames = (AnimationStateAccessor) slot.frames;
        frames.sneakyavclient$frame(0);
        frames.sneakyavclient$subFrame(0);
        frames.sneakyavclient$dirty(true);
        return frames;
    }

    /** All moving textures started at the same moment, so that several of one model keep step. */
    private void catchUp(Slot slot) {
        AnimationStateAccessor frames = first(slot);
        if (slot.cycle == 0) {
            do {
                slot.frames.tick();
                slot.cycle++;
            } while ((frames.sneakyavclient$frame() != 0 || frames.sneakyavclient$subFrame() != 0) && slot.cycle < 1_000_000);
        }
        for (long i = (ticks - 1) % slot.cycle; i > 0; i--) slot.frames.tick();
        next(slot);
        frames.sneakyavclient$dirty(true);
    }

    /** Every tick. */
    public static void tick() {
        now = System.nanoTime() / 1_000_000;
        ItemSheet sheet = live;
        if (sheet == null) return;
        sheet.quick = 0;
        sheet.arrive();
        if (!sheet.waiting.isEmpty()) sheet.makeRoom();
        while (!sheet.old.isEmpty() && now - sheet.old.peek().since > OLD) sheet.old.poll().close();
        for (Slot slot : sheet.there) if (slot.frames != null && now - slot.seen > FRAMES) sheet.stop(slot);
    }
}
