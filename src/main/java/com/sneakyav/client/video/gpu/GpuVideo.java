package com.sneakyav.client.video.gpu;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.sneakyav.client.video.media.FrameBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * GPU side of one screen on the 26.4 GPU API ({@code com.mojang.renderpearl.api}), the same on OpenGL and Vulkan.
 * This class and {@code MapRendererMixin} are what a Minecraft drop is most likely to break.
 * <ul>
 *   <li>Plane sets: three R8 textures (Y, U, V), each as wide as the decoder's stride, written straight from the
 *       {@link FrameBuffer}. A screen keeps a ring of {@code planeSets} of them and writes the next one each frame, so
 *       a write never targets a texture the GPU may still be reading for an earlier frame (the research build had one
 *       set, and its second screen paid ~7 ms per upload on llvmpipe).</li>
 *   <li>Targets: RGBA8 render targets (the whole picture for a quad, one per tile for a map wall), each with a small
 *       uniform buffer saying which part of the picture it shows. They are registered with the TextureManager, so
 *       {@code RenderTypes.text(id)} samples them like any texture.</li>
 *   <li>Per frame: {@link #upload}, then {@link #convert}: one render pass per target drawing a fullscreen triangle
 *       with {@code sneakyav:core/yuv_video}, the pattern vanilla's lightmap uses.</li>
 * </ul>
 */
public final class GpuVideo implements AutoCloseable {
    static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
            .withUniform("PlaneY", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("PlaneU", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("PlaneV", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("VideoParams", UniformType.UNIFORM_BUFFER)
            .build();

    static final RenderPipeline PIPELINE = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("sneakyav", "pipeline/yuv_video"))
            .withVertexShader(Identifier.fromNamespaceAndPath("sneakyav", "core/yuv_video"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("sneakyav", "core/yuv_video"))
            .withBindGroupLayout(LAYOUT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withColorTargetState(ColorTargetState.DEFAULT)
            .withCull(false)
            .build();

    /** One RGBA target: the full picture, or one map tile of it. */
    public static final class Target implements AutoCloseable {
        public final Identifier id;
        final int x, y, w, h;
        /** What it shows of the picture and where, instead of x, y, w and h; null for a target that is all picture. */
        final MapPicture.Part part;
        final GpuTexture texture;
        final GpuTextureView view;
        final GpuBuffer ubo;
        int uboStrideY = -1, uboStrideUV = -1, uboPicW = -1, uboPicH = -1;

        /**
         * All or nothing: if any step fails (an Error too), what was made is closed again before the error goes on, so
         * a failed constructor leaves nothing behind for the caller to free.
         */
        Target(Identifier id, int x, int y, int w, int h, MapPicture.Part part) {
            this.id = id;
            this.part = part;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            GpuDevice d = RenderSystem.getDevice();
            GpuTexture tex = null;
            GpuTextureView v = null;
            GpuBuffer b = null;
            try {
                tex = d.createTexture("sneakyav " + id, GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_COPY_SRC
                        | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.RGBA8_UNORM, w, h, 1, 1);
                v = d.createTextureView(tex);
                b = d.createBuffer(() -> "sneakyav params " + id, GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, VideoParams.SIZE);
                GpuSampler s = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
                Minecraft.getInstance().getTextureManager().registerProvider(id, new ExternalTextureProvider(new TextureResources(tex, v, s)));
            } catch (Throwable e) {
                closeQuietly(v, tex, b);
                throw e;
            }
            texture = tex;
            view = v;
            ubo = b;
        }

        @Override
        public void close() {
            try {
                Minecraft.getInstance().getTextureManager().release(id);
            } catch (RuntimeException ignored) {
            }
            closeQuietly(view, texture, ubo);
        }
    }

    /** Y, U and V textures for one frame. */
    private static final class PlaneSet implements AutoCloseable {
        GpuTexture y, u, v;
        GpuTextureView yv, uv, vv;
        int strideY, strideUV, height;

        boolean fits(FrameBuffer f) {
            return y != null && f.strideY == strideY && f.strideUV == strideUV && f.height == height;
        }

        /** All or nothing: a failure (an Error too) leaves the set empty and the error goes on. */
        void create(FrameBuffer f) {
            close();
            GpuDevice d = RenderSystem.getDevice();
            int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
            try {
                y = d.createTexture("sneakyav Y", usage, GpuFormat.R8_UNORM, f.strideY, f.height, 1, 1);
                u = d.createTexture("sneakyav U", usage, GpuFormat.R8_UNORM, f.strideUV, f.chromaHeight(), 1, 1);
                v = d.createTexture("sneakyav V", usage, GpuFormat.R8_UNORM, f.strideUV, f.chromaHeight(), 1, 1);
                yv = d.createTextureView(y);
                uv = d.createTextureView(u);
                vv = d.createTextureView(v);
            } catch (Throwable e) {
                close();
                throw e;
            }
            strideY = f.strideY;
            strideUV = f.strideUV;
            height = f.height;
        }

        @Override
        public void close() {
            closeQuietly(yv, uv, vv, y, u, v);
            y = u = v = null;
            yv = uv = vv = null;
        }
    }

    private final PlaneSet[] ring;
    private int next;
    private PlaneSet pending;
    private int picW, picH;
    final List<Target> targets = new ArrayList<>();
    private final ByteBuffer params = ByteBuffer.allocateDirect(VideoParams.SIZE);
    /** CPU time on the render thread, for STATUS. */
    public long uploadNanos, convertNanos, frames;

    public GpuVideo(int planeSets) {
        ring = new PlaneSet[planeSets];
        for (int i = 0; i < ring.length; i++) ring[i] = new PlaneSet();
    }

    public List<Target> targets() {
        return targets;
    }

    /** Closes each, whatever the others do. */
    static void closeQuietly(AutoCloseable... all) {
        for (AutoCloseable c : all) {
            try {
                if (c != null) c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Adds a target. Ownership passes to this object once the constructor returns; if it fails nothing of it is left
     * (targets made before it stay, for {@link #close}).
     */
    public Target addTarget(Identifier id, int x, int y, int w, int h) {
        Target t = new Target(id, x, y, w, h, null);
        targets.add(t);
        return t;
    }

    /** The same for a map that shows {@code part} on a texture of {@code size} x {@code size}. */
    public Target addTarget(Identifier id, int size, MapPicture.Part part) {
        Target t = new Target(id, 0, 0, size, size, part);
        targets.add(t);
        return t;
    }

    /** Render thread, outside any render pass: write one decoded frame into the next plane set. */
    public void upload(FrameBuffer f) {
        RenderSystem.assertOnRenderThread();
        if (!f.filled() || targets.isEmpty()) return; // never upload a buffer without a picture
        long t0 = System.nanoTime();
        PlaneSet ps = ring[next];
        next = (next + 1) % ring.length;
        if (!ps.fits(f)) ps.create(f);
        CommandEncoder enc = RenderSystem.getDevice().createCommandEncoder();
        enc.writeToTexture(ps.y, f.y(), 0, 0, 0, 0, f.strideY, f.height);
        enc.writeToTexture(ps.u, f.u(), 0, 0, 0, 0, f.strideUV, f.chromaHeight());
        enc.writeToTexture(ps.v, f.v(), 0, 0, 0, 0, f.strideUV, f.chromaHeight());
        pending = ps;
        picW = f.width;
        picH = f.height;
        uploadNanos += System.nanoTime() - t0;
    }

    /**
     * Render thread, outside any render pass: convert the uploaded frame into every target. Target rectangles are in
     * pixels of {@code refW x refH} (the largest rendition); a smaller rendition is sampled with the same picture UVs,
     * so tiles stay put when the rendition changes. Returns false when there was nothing to convert.
     */
    public boolean convert(int refW, int refH) {
        PlaneSet ps = pending;
        if (ps == null) return false;
        pending = null;
        long t0 = System.nanoTime();
        CommandEncoder enc = RenderSystem.getDevice().createCommandEncoder();
        GpuSampler lin = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        for (Target t : targets) {
            if (t.uboStrideY != ps.strideY || t.uboStrideUV != ps.strideUV || t.uboPicW != picW || t.uboPicH != picH) {
                params.clear();
                double sx = (double) picW / refW, sy = (double) picH / refH;
                // edges, not sizes, are scaled: neighbouring tiles share an edge, so no pixel row is lost or doubled
                int x0 = (int) Math.round(t.x * sx), y0 = (int) Math.round(t.y * sy);
                int x1 = (int) Math.round((t.x + t.w) * sx), y1 = (int) Math.round((t.y + t.h) * sy);
                if (t.part != null) VideoParams.pack(params, picW, picH, ps.strideY, ps.strideUV, t.part);
                else VideoParams.pack(params, picW, picH, ps.strideY, ps.strideUV, x0, y0, x1 - x0, y1 - y0);
                params.flip();
                enc.writeToBuffer(t.ubo.slice(), params);
                t.uboStrideY = ps.strideY;
                t.uboStrideUV = ps.strideUV;
                t.uboPicW = picW;
                t.uboPicH = picH;
            }
            try (RenderPass pass = enc.createRenderPass(() -> "sneakyav yuv", RenderPassLayouts.COLOR_ONLY, t.view)) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(PIPELINE, pass.activeSubpass()));
                pass.setUniform("PlaneY", ps.yv, lin);
                pass.setUniform("PlaneU", ps.uv, lin);
                pass.setUniform("PlaneV", ps.vv, lin);
                pass.setUniform("VideoParams", t.ubo);
                pass.draw(3, 1, 0, 0);
            }
        }
        convertNanos += System.nanoTime() - t0; // CPU time to record; the GPU work itself is asynchronous
        frames++;
        return true;
    }

    /** GPU objects ({@link #targets} textures and buffers, plane textures) a screen of this shape makes at most. */
    public static int objects(int targets, int planeSets) {
        return targets * 2 + planeSets * 3;
    }

    @Override
    public void close() {
        for (PlaneSet ps : ring) closeQuietly(ps);
        for (Target t : targets) closeQuietly(t);
        targets.clear();
        pending = null;
    }
}
