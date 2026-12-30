package com.sneakyav.client.relief.sheet;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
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
 * later if it is large. When the sheet is full, what nobody has seen for some time goes, and if that isn't enough the
 * sheet gets larger. The frames of moving textures are there only while somebody sees them.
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

    private static final ExecutorService READERS = readers();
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
    /** When there was last no room even on a sheet made again, and for how many pixels. */
    private long full = Long.MIN_VALUE / 2;
    private long fullFor;
    /** As often as Minecraft has moved its textures on. */
    private long ticks;

    private record Old(TextureResources texture, GpuTextureView[] views, long since) {
        void close() {
            for (GpuTextureView view : views) view.close();
            texture.close();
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
        make(SIZES[0][0], SIZES[0][1]);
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
        if (slot.reading || slot.broken || slot.state == Slot.State.THERE && (!slot.animated() || slot.frames != null)) return;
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
        IntBuffer in = MemoryUtil.memIntBuffer(picture.getPointer(), from * picture.getHeight()), out = MemoryUtil.memIntBuffer(framed.getPointer(), across * down);
        for (int y = 0; y < down; y++) {
            int row = Math.clamp(y - padding, 0, height - 1) * from;
            for (int x = 0; x < across; x++) out.put(y * across + x, in.get(row + Math.clamp(x - padding, 0, width - 1)));
        }
        return framed;
    }

    /** Puts what has been read on the sheet. */
    private void arrive() {
        for (Slot.Read read; (read = reads.poll()) != null; ) arrive(read);
    }

    private void arrive(Slot.Read read) {
        Slot slot = read.slot();
        slot.reading = false;
        SpriteContents contents = slot.sprite.contents();
        try {
            if (read.error() != null) throw read.error();
            if (slot.state != Slot.State.THERE) {
                if (read.first() == null || !place(slot)) {
                    slot.state = Slot.State.AWAY;
                    return;
                }
                read.first().writeToGpuTexture(encoder(), texture(), 0, 0, slot.atX, slot.atY);
                slot.state = Slot.State.THERE;
                slot.came = now;
                there.add(slot);
            }
            if (slot.animated() && slot.frames == null && now - slot.seen < FRAMES) start(slot);
        } catch (Throwable e) {
            slot.broken = true;
            LOG.warn("Couldn't show the texture {}", contents.name(), e);
        } finally {
            read.close();
            SpriteImages.release(contents);
        }
    }

    private boolean place(Slot slot) {
        Shelves.Place place = shelves.put(slot.fullWidth(), slot.fullHeight());
        if (place == null) {
            long pixels = (long) slot.fullWidth() * slot.fullHeight();
            boolean known = now - full < REFUSED && pixels >= fullFor;
            if (known || !again(slot)) {
                slot.refused = now;
                if (known) return false;
                full = now;
                fullFor = pixels;
                LOG.warn("No room for the texture {} with {} others", slot.sprite.contents().name(), there.size());
                int largest = atlas.maxSupportedTextureSize();
                if (slot.fullWidth() > largest || slot.fullHeight() > largest) {
                    slot.broken = true;
                    full = Long.MIN_VALUE / 2; // says nothing about others
                }
                return false;
            }
            place = shelves.put(slot.fullWidth(), slot.fullHeight());
            if (place == null) return false;
        }
        move(slot, place);
        return true;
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

    /** Makes the sheet again without what nobody has seen lately, and larger if it has to be, with room for {@code more}. */
    private boolean again(Slot more) {
        for (long unseen : UNSEEN) {
            List<Slot> stay = there.stream().filter(slot -> now - slot.seen < unseen)
                    .sorted(Comparator.comparingInt((Slot slot) -> -slot.fullHeight()).thenComparingInt(slot -> -slot.fullWidth())).toList();
            long pixels = (long) more.fullWidth() * more.fullHeight();
            for (Slot slot : stay) pixels += (long) slot.fullWidth() * slot.fullHeight();
            int largest = atlas.maxSupportedTextureSize();
            for (int[] size : SIZES) {
                if (size[0] > largest || size[1] > largest) break;
                boolean last = size[0] == largest && size[1] == largest || size == SIZES[SIZES.length - 1];
                if (pixels > (last ? 1 : FULL) * size[0] * size[1]) continue;
                Shelves planned = new Shelves(size[0], size[1]);
                planned.put(1, 1);
                List<Shelves.Place> places = new ArrayList<>(stay.size());
                for (Slot slot : stay) {
                    Shelves.Place place = planned.put(slot.fullWidth(), slot.fullHeight());
                    if (place == null) break;
                    places.add(place);
                }
                if (places.size() < stay.size() || !planned.fits(more.fullWidth(), more.fullHeight())) continue;
                if (again(size, planned, stay, places)) return true;
                break; // nor for a larger one
            }
        }
        return false;
    }

    private boolean again(int[] size, Shelves planned, List<Slot> stay, List<Shelves.Place> places) {
        Old before = new Old(access.sneakyavclient$texture(), access.sneakyavclient$views(), now);
        Shelves shelvesBefore = shelves;
        int widthBefore = width, heightBefore = height;
        try {
            make(size[0], size[1]);
            for (int i = 0; i < stay.size(); i++) {
                Slot slot = stay.get(i);
                Shelves.Place place = places.get(i);
                encoder().copyTextureToTexture(before.texture.texture(), texture(), 0, place.x(), place.y(), slot.atX, slot.atY, slot.fullWidth(), slot.fullHeight());
            }
        } catch (RuntimeException | OutOfMemoryError e) { // the graphics card has no room for both: go on with the one there is
            LOG.warn("Couldn't make a sheet of {}x{} for item textures", size[0], size[1], e);
            if (access.sneakyavclient$texture() != before.texture) old.add(new Old(access.sneakyavclient$texture(), access.sneakyavclient$views(), now));
            access.sneakyavclient$texture(before.texture);
            access.sneakyavclient$views(before.views);
            access.sneakyavclient$width(widthBefore);
            access.sneakyavclient$height(heightBefore);
            access.sneakyavclient$textures().registerProvider(atlas.location(), new ExternalTextureProvider(before.texture));
            width = widthBefore;
            height = heightBefore;
            shelves = shelvesBefore;
            return false;
        }
        old.add(before);
        generation++; // for whoever asks from another thread meanwhile
        shelves = planned;
        for (int i = 0; i < stay.size(); i++) {
            Slot slot = stay.get(i);
            move(slot, places.get(i));
            if (slot.framesInfo != null) info(slot);
        }
        Set<Slot> gone = new HashSet<>(there);
        stay.forEach(gone::remove);
        for (Slot slot : gone) {
            stop(slot);
            away(slot);
        }
        there.clear();
        there.addAll(stay);
        generation++;
        LOG.info("Item textures: {} of {} on a sheet of {}x{}", there.size(), access.sneakyavclient$sprites().size(), width, height);
        return true;
    }

    /** A new, clear sheet. */
    private void make(int width, int height) {
        access.sneakyavclient$create(width, height, 0);
        this.width = width;
        this.height = height;
        shelves = new Shelves(width, height);
        shelves.put(1, 1); // stays clear, for what isn't there yet
        encoder().clearColorTexture(texture(), new Vector4f());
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
        info(slot);
        slot.frames = slot.sprite.contents().createAnimationState(slot.framesInfo.slice(0, infoSize()), infoSize());
        slot.tick = -1;
        if (slot.frames == null) stop(slot);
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

    /** Minecraft is about to show the next frame of all moving textures of {@code atlas}: it gets those that somebody sees. */
    public static void frames(TextureAtlas atlas) {
        ItemSheet sheet = live;
        if (sheet != null && sheet.atlas == atlas) sheet.frames();
    }

    private void frames() {
        ticks++;
        List<SpriteContents.AnimationState> moving = new ArrayList<>(), anew = new ArrayList<>();
        for (Slot slot : there) {
            if (slot.frames == null || now - slot.seen > STILL) continue;
            if (slot.tick == ticks - 1) {
                moving.add(slot.frames);
            } else {
                catchUp(slot);
                anew.add(slot.frames);
            }
            slot.tick = ticks;
        }
        if (!anew.isEmpty()) {
            access.sneakyavclient$animations(anew);
            access.sneakyavclient$draw();
        }
        access.sneakyavclient$animations(moving);
    }

    /** All moving textures started at the same moment, so that several of one model keep step. */
    private void catchUp(Slot slot) {
        AnimationStateAccessor frames = (AnimationStateAccessor) slot.frames;
        frames.sneakyavclient$frame(0);
        frames.sneakyavclient$subFrame(0);
        if (slot.cycle == 0) {
            do {
                slot.frames.tick();
                slot.cycle++;
            } while ((frames.sneakyavclient$frame() != 0 || frames.sneakyavclient$subFrame() != 0) && slot.cycle < 1_000_000);
        }
        for (long i = ticks % slot.cycle; i > 0; i--) slot.frames.tick();
        frames.sneakyavclient$dirty(true);
    }

    /** Every tick. */
    public static void tick() {
        now = System.nanoTime() / 1_000_000;
        ItemSheet sheet = live;
        if (sheet == null) return;
        sheet.quick = 0;
        sheet.arrive();
        while (!sheet.old.isEmpty() && now - sheet.old.peek().since > OLD) sheet.old.poll().close();
        for (Slot slot : sheet.there) if (slot.frames != null && now - slot.seen > FRAMES) sheet.stop(slot);
    }
}
