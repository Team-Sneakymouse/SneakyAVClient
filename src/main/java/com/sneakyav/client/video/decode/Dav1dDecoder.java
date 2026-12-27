package com.sneakyav.client.video.decode;

import com.sneakyav.client.video.media.Picture;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * dav1d (VideoLAN's AV1 decoder, BSD-2) through Java FFM, no JNI shim. Struct offsets are from the dav1d 1.5 headers
 * (include/dav1d/dav1d.h, headers.h, picture.h, data.h) on 64-bit targets, measured with gcc against the 1.5.5
 * headers: Dav1dSettings (96 bytes) n_threads @0, max_frame_delay @4, apply_grain @8, all_layers @16, frame_size_limit
 * @20, allocator.cookie @24, allocator.alloc_picture_callback @32, allocator.release_picture_callback @40,
 * logger.callback @56; Dav1dData.sz @8; Dav1dPicture (272 bytes) data[3] @16, stride[2] @40, p.w @56, p.h @60,
 * p.layout @64, p.bpc @68, allocator_data @264; Dav1dSequenceHeader (808 bytes) max_width @4, max_height @8, layout
 * @12, hbd @32. {@link #API_MAJOR} is checked against {@code dav1d_version_api()} so a library with another ABI is
 * refused rather than misread.
 *
 * <p>The worst case is fixed: one thread and max_frame_delay 1 (one frame in flight, one picture out per frame in),
 * film grain not applied (no extra output picture) and only the highest spatial layer out. Before a segment is fed,
 * {@link #admit} reads its sequence header: only 8-bit 4:2:0 within the size the decoder was made for gets in.
 *
 * <p>Picture memory is bounded by construction: dav1d gets its pictures from our allocator (an FFM upcall), which
 * refuses any picture larger than the admitted sequence header's maximum (and the decoder's), or not 8-bit 4:2:0, and
 * hands out at most {@link com.sneakyav.client.video.media.Limits#DAV1D_PICTURES} pictures of the largest size in
 * bytes: the part of the screen's reservation that is for dav1d's pictures. Hidden reference frames and frame-size
 * overrides go through it like every other picture. Sizes, strides and alignment are dav1d's own allocator's
 * (src/picture.c: 128-pixel aligned planes, 64-byte aligned pointers, 64 bytes of padding). With one thread dav1d calls
 * both callbacks on the thread that calls it (picture.h), which is the player's decode thread. Released buffers are
 * kept for reuse (within the same bound) and freed when the decoder closes.
 */
public final class Dav1dDecoder implements VideoDecoder {
    /**
     * dav1d returns -errno, and EAGAIN differs: 11 on Linux and Windows (MSVC and mingw), 35 on macOS. Set at load for
     * the OS we run on; an OS we don't know refuses to load rather than guess (a wrong value would make "send more
     * data" look like a decode error, or the other way round). ENOMEM (12) and EINVAL (22) are the same on all three.
     */
    private static volatile int EAGAIN;

    /** dav1d's "try again" code on {@code osName}, or null for an OS we don't know. */
    static Integer eagain(String osName) {
        String os = osName.toLowerCase(java.util.Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin")) return -35; // macOS first: "darwin" contains "win"
        if (os.contains("linux") || os.contains("windows")) return -11;
        return null;
    }
    /** dav1d API major version the offsets above belong to (dav1d 1.x = API 7). */
    static final int API_MAJOR = 7;
    /** Absolute cap: refuse pictures above 4096 x 2304 pixels (dav1d checks a frame's area before allocating it). */
    public static final int FRAME_SIZE_LIMIT = 4096 * 2304;

    private record Lib(Path path, String version, MethodHandle defaults, MethodHandle open, MethodHandle dataCreate,
                       MethodHandle dataUnref, MethodHandle sendData, MethodHandle getPicture, MethodHandle pictureUnref,
                       MethodHandle flush, MethodHandle close, MethodHandle parseSequenceHeader) {
    }

    private static volatile Lib lib;

    /** Loads the library once and checks its API version. Throws if it can't be used. */
    public static synchronized String load(Path path) {
        if (lib != null && lib.path.equals(path)) return lib.version;
        Integer again = eagain(System.getProperty("os.name"));
        if (again == null) throw new IllegalStateException("dav1d: don't know EAGAIN on " + System.getProperty("os.name"));
        EAGAIN = again;
        try {
            Linker l = Linker.nativeLinker();
            SymbolLookup sl = SymbolLookup.libraryLookup(path, Arena.global());
            MethodHandle versionApi = l.downcallHandle(sl.find("dav1d_version_api").orElseThrow(), FunctionDescriptor.of(JAVA_INT));
            int api = (int) versionApi.invoke();
            if ((api >>> 16) != API_MAJOR) throw new IllegalStateException("dav1d API " + (api >>> 16) + ", need " + API_MAJOR);
            MethodHandle version = l.downcallHandle(sl.find("dav1d_version").orElseThrow(), FunctionDescriptor.of(ADDRESS));
            String v = ((MemorySegment) version.invoke()).reinterpret(64).getString(0);
            lib = new Lib(path, v,
                    l.downcallHandle(sl.find("dav1d_default_settings").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS)),
                    l.downcallHandle(sl.find("dav1d_open").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)),
                    l.downcallHandle(sl.find("dav1d_data_create").orElseThrow(), FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG)),
                    l.downcallHandle(sl.find("dav1d_data_unref").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS)),
                    l.downcallHandle(sl.find("dav1d_send_data").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)),
                    l.downcallHandle(sl.find("dav1d_get_picture").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)),
                    l.downcallHandle(sl.find("dav1d_picture_unref").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS)),
                    l.downcallHandle(sl.find("dav1d_flush").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS)),
                    l.downcallHandle(sl.find("dav1d_close").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS)),
                    l.downcallHandle(sl.find("dav1d_parse_sequence_header").orElseThrow(),
                            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG)));
            return v;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private final Lib l;
    private final Arena arena = Arena.ofShared();
    private final MemorySegment ctxPtr, ctx, data, pic;
    private final int maxWidth, maxHeight;
    /** The admitted sequence header's largest frame (the decoder's largest until one is admitted). */
    private volatile int admittedWidth, admittedHeight;
    /** Our picture allocator: bytes it may have out (in use or kept for reuse), and what it has. */
    private final long pictureBudget;
    private long pictureBytes;
    private final List<long[]> pooled = new ArrayList<>(); // {raw address, size}
    /** For tests and STATUS: the most picture bytes held at once, and pictures refused. */
    volatile long peakPictureBytes, refusedPictures;
    /** For tests: the thread of the last allocator callback. */
    volatile Thread callbackThread;

    /** Needs {@link #load} first. Pictures up to 4096 x 2304. */
    public Dav1dDecoder(int threads) {
        this(threads, 4096, 2304);
    }

    public Dav1dDecoder(int threads, int maxWidth, int maxHeight) {
        this(threads, maxWidth, maxHeight,
                com.sneakyav.client.video.media.Limits.DAV1D_PICTURES * com.sneakyav.client.video.media.Limits.dav1dPictureBytes(maxWidth, maxHeight));
    }

    /**
     * @param maxWidth  with {@code maxHeight}: the largest picture this decoder takes, what the screen reserved memory
     *                  for. Segments whose sequence header says larger are refused ({@link #admit}), and dav1d's own
     *                  area limit stops a frame above it before allocating
     */
    Dav1dDecoder(int threads, int maxWidth, int maxHeight, long pictureBudget) {
        if (threads < 1 || maxWidth < 1 || maxHeight < 1) throw new IllegalArgumentException("threads and sizes must be positive");
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;
        this.admittedWidth = maxWidth;
        this.admittedHeight = maxHeight;
        this.pictureBudget = pictureBudget;
        int maxPixels = (int) Math.min((long) maxWidth * maxHeight, FRAME_SIZE_LIMIT);
        l = lib;
        if (l == null) throw new IllegalStateException("dav1d not loaded");
        MemorySegment opened = null; // the context, once dav1d_open made one: closed again if anything after fails
        try {
            MemorySegment settings = arena.allocate(1024);
            l.defaults.invoke(settings);
            settings.set(JAVA_INT, 0, threads);            // n_threads (0 would be "all cores")
            settings.set(JAVA_INT, 4, 1);                  // max_frame_delay: low latency, one frame in flight
            settings.set(JAVA_INT, 8, 0);                  // apply_grain off: no second picture per frame
            settings.set(JAVA_INT, 16, 0);                 // all_layers off: the highest spatial layer only
            settings.set(JAVA_INT, 20, maxPixels);         // frame_size_limit (area)
            settings.set(ADDRESS, 56, MemorySegment.NULL);  // logger.callback: dav1d writes nothing itself (errors come
                                                            // back as return codes, which the player logs, throttled)
            settings.set(ADDRESS, 24, MemorySegment.NULL);  // allocator.cookie: the callbacks are bound to this decoder
            settings.set(ADDRESS, 32, ALLOC_UPCALL.bind(this, arena));
            settings.set(ADDRESS, 40, RELEASE_UPCALL.bind(this, arena));
            ctxPtr = arena.allocate(ADDRESS);
            int r = (int) l.open.invoke(ctxPtr, settings);
            if (r != 0) throw new IllegalStateException("dav1d_open " + r);
            opened = ctxPtr;
            ctx = ctxPtr.get(ADDRESS, 0);
            data = arena.allocate(128);
            pic = arena.allocate(512);
        } catch (Throwable t) {
            abandon(opened); // before the arena: dav1d may still call our callbacks while it closes
            if (t instanceof RuntimeException e) throw e;
            throw new IllegalStateException(t);
        }
    }

    /** A constructor that failed: closes what dav1d opened, frees any kept pictures, then the arena. */
    private void abandon(MemorySegment openedCtxPtr) {
        if (openedCtxPtr != null) {
            try {
                l.close.invoke(openedCtxPtr);
            } catch (Throwable ignored) {
            }
        }
        synchronized (this) {
            for (long[] b : pooled) free(b[0], b[1]);
            pooled.clear();
        }
        arena.close();
    }

    @Override
    public void decode(byte[] frame, Sink sink) {
        try {
            long n = frame.length;
            MemorySegment buf = ((MemorySegment) l.dataCreate.invoke(data, n));
            if (buf.equals(MemorySegment.NULL)) throw new IllegalStateException("dav1d_data_create failed");
            try {
                MemorySegment.copy(frame, 0, buf.reinterpret(n), ValueLayout.JAVA_BYTE, 0, frame.length);
                while (true) {
                    int r = (int) l.sendData.invoke(ctx, data);
                    if (r < 0 && r != EAGAIN) throw new IllegalStateException("dav1d_send_data " + r);
                    drain(sink);
                    if (data.get(JAVA_LONG, 8) == 0) break;
                }
            } finally {
                // input dav1d hasn't taken (an error, or draining threw while it waited): ours to give back
                if (data.get(JAVA_LONG, 8) != 0) l.dataUnref.invoke(data);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    @Override
    public String admit(byte[] sequenceHeader) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment header = a.allocate(SEQUENCE_HEADER_BYTES);
            MemorySegment buf = a.allocate(Math.max(1, sequenceHeader.length));
            MemorySegment.copy(sequenceHeader, 0, buf, ValueLayout.JAVA_BYTE, 0, sequenceHeader.length);
            int r = (int) l.parseSequenceHeader.invoke(header, buf, (long) sequenceHeader.length);
            int w = header.get(JAVA_INT, 4), h = header.get(JAVA_INT, 8);
            // Dav1dSequenceHeader: max_width/height at 4/8, layout 12, mtrx 24, hbd 32, color_range 33 (gcc, 1.5.5)
            String refused = admission(r, w, h, header.get(JAVA_INT, 12), header.get(ValueLayout.JAVA_BYTE, 32),
                    header.get(JAVA_INT, 24), header.get(ValueLayout.JAVA_BYTE, 33), maxWidth, maxHeight);
            if (refused == null) { // pictures of this segment are at most this large
                admittedWidth = w;
                admittedHeight = h;
            }
            return refused;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    static final long SEQUENCE_HEADER_BYTES = 808;

    /** dav1d's matrix coefficients: BT.709, and "unspecified" (which we show as BT.709). */
    static final int MC_BT709 = 1, MC_UNSPECIFIED = 2;

    /**
     * Why a segment whose sequence header parsed to these values can't be decoded here, or null if it can. The shader
     * converts with BT.709 in limited range (VideoParams), so only that is admitted, an unspecified matrix taken as 709.
     */
    static String admission(int parsed, int width, int height, int layout, int hbd, int matrix, int fullRange,
                            int maxWidth, int maxHeight) {
        if (parsed != 0) return "segment doesn't start with a sequence header (" + parsed + ")";
        if (hbd != 0) return "only 8-bit video is supported";
        if (layout != LAYOUT_I420) return "only 4:2:0 video is supported, got layout " + layout;
        if (matrix != MC_BT709 && matrix != MC_UNSPECIFIED) return "only BT.709 colour is supported, got matrix " + matrix;
        if (fullRange != 0) return "only limited-range video is supported, got full range";
        if (width < 1 || height < 1 || width > maxWidth || height > maxHeight)
            return "stream up to " + width + "x" + height + ", more than the feed's " + maxWidth + "x" + maxHeight;
        return null;
    }

    private void drain(Sink sink) throws Throwable {
        int r;
        while ((r = (int) l.getPicture.invoke(ctx, pic)) == 0) {
            try {
                // Dav1dPicture: data[3] at 16/24/32, stride[2] at 40/48, p.w/h/layout/bpc at 56/60/64/68
                int w = pic.get(JAVA_INT, 56), h = pic.get(JAVA_INT, 60), layout = pic.get(JAVA_INT, 64), bpc = pic.get(JAVA_INT, 68);
                long sy = pic.get(JAVA_LONG, 40), suv = pic.get(JAVA_LONG, 48);
                MemorySegment py = pic.get(ADDRESS, 16), pu = pic.get(ADDRESS, 24), pv = pic.get(ADDRESS, 32);
                String bad = check(w, h, layout, bpc, sy, suv, py.address(), pu.address(), pv.address());
                if (bad != null) throw new IllegalStateException(bad);
                int ch = (h + 1) / 2;
                sink.accept(new Picture(w, h, py.reinterpret(sy * h), (int) sy,
                        pu.reinterpret(suv * ch), pv.reinterpret(suv * ch), (int) suv));
            } finally {
                l.pictureUnref.invoke(pic);
            }
        }
        if (r != EAGAIN) throw new IllegalStateException("dav1d_get_picture " + r);
    }

    /** dav1d's I420 layout; the GPU path only handles 8-bit 4:2:0. */
    static final int LAYOUT_I420 = 1;

    /** Why a decoded picture can't be used, or null if it can: anything but sane 8-bit 4:2:0 is refused. */
    static String check(int w, int h, int layout, int bpc, long strideY, long strideUV, long y, long u, long v) {
        if (bpc != 8) return "only 8-bit video is supported, got " + bpc + "-bit";
        if (layout != LAYOUT_I420) return "only 4:2:0 video is supported, got layout " + layout;
        if (w < 1 || h < 1 || w > 4096 || h > 2304) return "bad picture size " + w + "x" + h;
        if (strideY < w || strideY > 16384 || strideUV < (w + 1) / 2 || strideUV > 16384) return "bad strides " + strideY + "/" + strideUV;
        if (y == 0 || u == 0 || v == 0) return "missing picture planes";
        return null;
    }

    @Override
    public void flush() {
        try {
            l.flush.invoke(ctx);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    @Override
    public String name() {
        return "dav1d " + l.version;
    }

    /**
     * Frees the context (dav1d releases every picture it holds through our allocator), then the kept pictures, then the
     * arena (the callbacks); none failing stops the others, and nothing is thrown.
     */
    @Override
    public void close() {
        try {
            l.close.invoke(ctxPtr);
        } catch (Throwable ignored) {
        }
        synchronized (this) {
            for (long[] b : pooled) free(b[0], b[1]);
            pooled.clear();
        }
        try {
            arena.close();
        } catch (Throwable ignored) {
        }
    }

    // --- picture allocator (FFM upcalls from dav1d; never throws into native code) ---------------------------------

    private static final int DAV1D_ENOMEM = -12, DAV1D_EINVAL = -22, ALIGN = 64;
    private static final MethodHandle MALLOC, FREE;
    private static final Upcall ALLOC_UPCALL, RELEASE_UPCALL;

    static {
        Linker linker = Linker.nativeLinker();
        SymbolLookup libc = linker.defaultLookup();
        MALLOC = linker.downcallHandle(libc.find("malloc").orElseThrow(), FunctionDescriptor.of(ADDRESS, JAVA_LONG));
        FREE = linker.downcallHandle(libc.find("free").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS));
        try {
            MethodHandles.Lookup lk = MethodHandles.lookup();
            ALLOC_UPCALL = new Upcall(lk.findVirtual(Dav1dDecoder.class, "allocPicture",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class)), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
            RELEASE_UPCALL = new Upcall(lk.findVirtual(Dav1dDecoder.class, "releasePicture",
                    MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class)), FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private record Upcall(MethodHandle target, FunctionDescriptor descriptor) {
        MemorySegment bind(Dav1dDecoder d, Arena arena) {
            return Linker.nativeLinker().upcallStub(target.bindTo(d), descriptor, arena);
        }
    }

    /** dav1d_default_picture_alloc's size for an 8-bit 4:2:0 picture: luma stride, chroma stride, whole buffer. */
    static long[] layout(int w, int h) {
        return new long[]{strideY(w), strideUV(w), size(w, h)};
    }

    private static long strideY(int w) {
        long s = (w + 127L) & ~127L;
        return (s & 1023) == 0 ? s + ALIGN : s;
    }

    private static long strideUV(int w) {
        long s = ((w + 127L) & ~127L) >> 1;
        return (s & 1023) == 0 ? s + ALIGN : s;
    }

    /** A picture's buffer size (as {@link #layout}'s third value), worked out without allocating: release upcalls use it. */
    static long size(int w, int h) {
        long alignedH = (h + 127L) & ~127L;
        return strideY(w) * alignedH + 2 * strideUV(w) * (alignedH >> 1) + ALIGN;
    }

    /** Why a picture of these parameters gets no memory, or null if it may. */
    static String refusal(int w, int h, int layout, int bpc, int maxW, int maxH) {
        if (bpc != 8 || layout != LAYOUT_I420) return "not 8-bit 4:2:0";
        if (w < 1 || h < 1 || w > maxW || h > maxH) return w + "x" + h + " is outside " + maxW + "x" + maxH;
        return null;
    }

    @SuppressWarnings("unused") // upcall
    private int allocPicture(MemorySegment picPtr, MemorySegment cookie) {
        long raw = 0, size = 0; // ours until the picture holds it (allocator_data set): then dav1d's to release
        try {
            callbackThread = Thread.currentThread();
            MemorySegment p = picPtr.reinterpret(PICTURE_BYTES);
            int w = p.get(JAVA_INT, 56), h = p.get(JAVA_INT, 60), layout = p.get(JAVA_INT, 64), bpc = p.get(JAVA_INT, 68);
            if (refusal(w, h, layout, bpc, Math.min(admittedWidth, maxWidth), Math.min(admittedHeight, maxHeight)) != null) {
                refusedPictures++;
                return DAV1D_EINVAL;
            }
            long[] lay = layout(w, h);
            size = lay[2];
            raw = take(size);
            if (raw == 0) {
                refusedPictures++;
                return DAV1D_ENOMEM;
            }
            long base = (raw + ALIGN - 1) & -ALIGN;
            long alignedH = (h + 127L) & ~127L, ySize = lay[0] * alignedH, uvSize = lay[1] * (alignedH >> 1);
            p.set(ADDRESS, 16, MemorySegment.ofAddress(base));
            p.set(ADDRESS, 24, MemorySegment.ofAddress(base + ySize));
            p.set(ADDRESS, 32, MemorySegment.ofAddress(base + ySize + uvSize));
            p.set(JAVA_LONG, 40, lay[0]);
            p.set(JAVA_LONG, 48, lay[1]);
            p.set(JAVA_LONG, 264, raw); // allocator_data: what to give back
            return 0;
        } catch (Throwable t) {
            if (raw != 0) give(raw, size); // not installed: back to the pool (or freed), never lost
            refusedPictures++;
            return DAV1D_ENOMEM;
        }
    }

    @SuppressWarnings("unused") // upcall
    private void releasePicture(MemorySegment picPtr, MemorySegment cookie) {
        try {
            MemorySegment p = picPtr.reinterpret(PICTURE_BYTES);
            long raw = p.get(JAVA_LONG, 264);
            int w = p.get(JAVA_INT, 56), h = p.get(JAVA_INT, 60);
            if (raw != 0) give(raw, size(w, h));
        } catch (Throwable ignored) {
        }
    }

    static final long PICTURE_BYTES = 272;

    /** What a buffer of {@code size} bytes costs: what malloc is asked for, the alignment slack included. */
    static long charged(long size) {
        return size + ALIGN - 1;
    }

    /**
     * A buffer of {@code size} bytes (plus alignment) within the budget, a kept one if it fits; 0 if none. The budget
     * counts each at {@link #charged}, taking and freeing alike.
     */
    private synchronized long take(long size) throws Throwable {
        for (int i = 0; i < pooled.size(); i++) {
            if (pooled.get(i)[1] == size) return pooled.remove(i)[0];
        }
        long cost = charged(size);
        while (pictureBytes + cost > pictureBudget && !pooled.isEmpty()) { // make room: kept buffers of other sizes go
            long[] b = pooled.remove(pooled.size() - 1);
            free(b[0], b[1]);
        }
        if (pictureBytes + cost > pictureBudget) return 0;
        long raw = ((MemorySegment) MALLOC.invokeExact(cost)).address();
        if (raw == 0) return 0;
        pictureBytes += cost;
        peakPictureBytes = Math.max(peakPictureBytes, pictureBytes);
        return raw;
    }

    private synchronized void give(long raw, long size) {
        try {
            pooled.add(new long[]{raw, size});
        } catch (Throwable t) { // no room to keep it (out of memory): freed now instead of lost
            free(raw, size);
        }
    }

    /** Frees a buffer for good. Holds the lock. */
    private void free(long raw, long size) {
        try {
            FREE.invokeExact(MemorySegment.ofAddress(raw));
        } catch (Throwable ignored) {
        }
        pictureBytes -= charged(size);
    }

    /** For tests: picture bytes allocated now (in use or kept). */
    synchronized long pictureBytes() {
        return pictureBytes;
    }
}
