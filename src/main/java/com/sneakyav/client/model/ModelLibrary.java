package com.sneakyav.client.model;

import com.mojang.blaze3d.platform.NativeImage;
import com.sneakyav.client.core.Warn;
import com.sneakyav.protocol.ModelFile;
import com.sneakyav.protocol.ModelFile.Texture;
import com.sneakyav.protocol.ModelMessage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * The models of the server we are on: from disk, or else downloaded, or else through the game connection. It says HAVE
 * when one is there with its pictures, and GONE when it let go of one nobody has seen for a while.
 *
 * <p>All on the client thread but reading, checking and unpacking files.
 */
final class ModelLibrary {
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");
    private static final int IHDR = 0x49484452, PLTE = 0x504C5445, IDAT = 0x49444154, IEND = 0x49454E44;
    private static final int HASH = 2 * ModelMessage.HASH_BYTES;
    private static final int MAX_SIDE = 4096, MAX_ASKED = 8, MAX_MODELS = 1024;
    /** Of one server's models and pictures together, unpacked. */
    private static final long MAX_MEMORY = 384L << 20;
    /** Once less than this is left, or as many models are here, those unused for {@link #UNUSED} ticks go. */
    private static final long SPARE_MEMORY = MAX_MEMORY / 4;
    private static final int MANY_MODELS = MAX_MODELS * 3 / 4, UNUSED = 20 * 60 * 2;

    /** One the server offered. {@code missing}: the pictures it still waits for; null while it waits for itself. */
    private static final class Model {
        ModelFile file;
        Set<String> missing;
        boolean ready;
        long bytes, used;
    }

    /** {@code steps}: its frames, one below the other. They don't close {@code resources} themselves. */
    record Picture(Identifier id, int steps, TextureResources resources, long bytes) {
    }

    private record Strip(NativeImage image, int steps) {
    }

    /** What came out of a file, and the memory it takes. */
    record Unpacked(Object made, long bytes) {
    }

    /** {@code texture}: null for a model. {@code missing}: not on disk. */
    private record Loading(Texture texture, boolean missing) {
    }

    private static final class Damaged extends IOException {
        Damaged() {
            super("arrived damaged");
        }
    }

    private final ModelStore store;
    private final Consumer<ModelMessage> send;
    private final ExecutorService files = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "SneakyAV models");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, Model> models = new HashMap<>();
    private final Map<String, Picture> pictures = new HashMap<>();
    /** What is left of it for this server. Taken before anything is unpacked. */
    private AtomicLong room = new AtomicLong(MAX_MEMORY);
    /** What is on its way, by {@link Texture#key()} or a model's hash. */
    private final Map<String, Loading> loading = new HashMap<>();
    /** Hashes to download or ask the server for, and those it is being done for. */
    private final LinkedHashSet<String> wanted = new LinkedHashSet<>();
    private final Set<String> asked = new HashSet<>();
    /** Those of them the server was asked for. */
    private final Set<String> fromServer = new HashSet<>();
    /** Pictures that can't be used, by {@link Texture#key()}. */
    private final Set<String> broken = new HashSet<>();
    private ModelSource source;
    private long ticks;
    /** Changes with every server, so nothing read for the last one arrives at this one. */
    private volatile int session;

    ModelLibrary(Path folder, Consumer<ModelMessage> send) {
        store = new ModelStore(folder);
        this.send = send;
    }

    void clear() {
        session++;
        models.clear();
        loading.clear();
        wanted.clear();
        asked.clear();
        fromServer.clear();
        broken.clear();
        source = null;
        List.copyOf(pictures.keySet()).forEach(this::release);
        room = new AtomicLong(MAX_MEMORY);
    }

    /** {@code source}: null for none. */
    void source(ModelSource source) {
        if (source != null && source.same(this.source)) return; // it knows whether that one answers
        this.source = source;
    }

    /** Null unless it is there with all its pictures. */
    ModelFile ready(String hash) {
        Model model = models.get(hash);
        return model == null || !model.ready ? null : model.file;
    }

    Map<String, Picture> pictures() {
        return pictures;
    }

    void offered(String hash) {
        if (models.size() >= MAX_MODELS || models.containsKey(hash)) return;
        Model model = new Model();
        model.used = ticks;
        models.put(hash, model);
        load(hash, null);
    }

    /** {@code used}: the models of all creatures there are. */
    void tick(Set<ModelFile> used) {
        ticks++;
        models.values().forEach(model -> {
            if (used.contains(model.file)) model.used = ticks;
        });
        if (ticks % 100 != 0 || room.get() >= SPARE_MEMORY && models.size() < MANY_MODELS) return;
        List<String> old = models.keySet().stream().filter(hash -> models.get(hash).ready && ticks - models.get(hash).used > UNUSED).toList();
        if (old.isEmpty()) return;
        for (String hash : old) {
            room.addAndGet(models.remove(hash).bytes);
            send.accept(new ModelMessage.Gone(hash));
        }
        releaseUnneeded();
    }

    private void releaseUnneeded() {
        Set<String> needed = new HashSet<>();
        for (Model model : models.values()) if (model.file != null) model.file.textures().forEach(t -> needed.add(t.key()));
        for (String key : List.copyOf(pictures.keySet())) if (!needed.contains(key)) release(key);
    }

    /** The models that need it won't be ready: what they already have goes. They stay known, so they aren't tried again. */
    private void failed(String key) {
        broken.add(key);
        for (Model model : models.values()) {
            if (model.ready || model.missing == null || !model.missing.contains(key)) continue;
            room.addAndGet(model.bytes);
            model.file = null;
            model.missing = null;
        }
        releaseUnneeded();
    }

    private void release(String key) {
        Picture picture = pictures.remove(key);
        Minecraft.getInstance().getTextureManager().release(picture.id);
        picture.resources.close();
        room.addAndGet(picture.bytes);
    }

    /** What can't be used isn't tried again on this server. {@code texture}: null for a model, whose hash the key is then. */
    private void load(String key, Texture texture) {
        if (!loading.containsKey(key)) fetch(key, texture);
    }

    private void fetch(String key, Texture texture) {
        loading.put(key, new Loading(texture, false));
        String hash = key.substring(0, HASH);
        AtomicLong room = this.room;
        unpack(key, texture, () -> {
            byte[] bytes = store.read(hash);
            try {
                return bytes == null ? null : unpacked(texture, hash, bytes, room);
            } catch (Damaged e) {
                return null;
            }
        }, () -> { });
    }

    /** A few at a time, so what has arrived but isn't unpacked yet stays small. */
    private void ask() {
        while (asked.size() < MAX_ASKED && !wanted.isEmpty()) {
            String hash = wanted.removeFirst();
            asked.add(hash);
            if (source == null || !source.usable()) {
                askServer(hash);
                continue;
            }
            int now = session;
            source.get(hash).whenComplete((bytes, failed) -> Minecraft.getInstance().execute(() -> {
                if (now != session) return;
                if (failed == null && bytes.length > 0) {
                    arrived(hash, bytes, true);
                    return;
                }
                LOG.debug("SneakyAV: couldn't download a model: {}", String.valueOf(failed));
                askServer(hash);
            }));
        }
    }

    private void askServer(String hash) {
        fromServer.add(hash);
        send.accept(new ModelMessage.Want(hash));
    }

    /** Through the game connection. */
    void arrived(String hash, byte[] bytes) {
        if (fromServer.remove(hash)) arrived(hash, bytes, false);
    }

    /** {@code downloaded}: if it is damaged, the server is asked. */
    private void arrived(String hash, byte[] bytes, boolean downloaded) {
        if (!asked.contains(hash)) return; // only what was asked for
        AtomicLong room = this.room;
        for (String key : missing(hash)) { // one picture may be used in several ways
            Texture texture = loading.get(key).texture;
            loading.put(key, new Loading(texture, false)); // once
            unpack(key, texture, () -> {
                Unpacked unpacked;
                try {
                    unpacked = unpacked(texture, hash, bytes, room);
                } catch (Damaged e) {
                    if (downloaded) return null;
                    throw e;
                }
                store.write(hash, bytes);
                return unpacked;
            }, () -> {
                if (loading.containsKey(key) && loading.get(key).missing && downloaded) { // damaged
                    if (asked.contains(hash) && !fromServer.contains(hash)) askServer(hash);
                    return;
                }
                if (!asked.remove(hash)) return;
                for (String late : missing(hash)) fetch(late, loading.get(late).texture); // found missing while this one was on its way
                ask();
            });
        }
    }

    private List<String> missing(String hash) {
        return loading.keySet().stream().filter(key -> key.startsWith(hash) && loading.get(key).missing).toList();
    }

    /** {@code after}: on the client thread, however it went. */
    private void unpack(String key, Texture texture, Callable<Unpacked> work, Runnable after) {
        int now = session;
        files.execute(() -> {
            if (now != session) return;
            Object made;
            try {
                made = work.call();
            } catch (Exception e) {
                Warn.warn(LOG, "model", "SneakyAV: a model can't be used; the server goes on sending its parts: {}", e);
                made = e;
            }
            Object done = made;
            Minecraft.getInstance().execute(() -> {
                if (now != session) {
                    if (done instanceof Unpacked(Strip strip, long bytes)) strip.image.close();
                    return;
                }
                if (done == null) {
                    loading.put(key, new Loading(texture, true));
                    String hash = key.substring(0, HASH);
                    if (!asked.contains(hash)) wanted.add(hash);
                    ask();
                } else if (done instanceof Unpacked unpacked) loaded(key, unpacked);
                else failed(key);
                after.run();
            });
        });
    }

    /** {@code texture}: null for a model. */
    static Unpacked unpacked(Texture texture, String hash, byte[] bytes, AtomicLong room) throws IOException {
        AtomicLong taken = new AtomicLong();
        try {
            if (texture != null && !ModelFile.hash(bytes).equals(hash)) throw new Damaged();
            Object made = texture == null ? model(hash, bytes, room, taken) : strip(texture, bytes, room, taken);
            return new Unpacked(made, taken.get());
        } catch (IOException | RuntimeException e) {
            room.addAndGet(taken.get());
            throw e;
        }
    }

    private static ModelFile model(String hash, byte[] bytes, AtomicLong room, AtomicLong taken) throws IOException {
        byte[] plain;
        try {
            plain = ModelFile.unzip(bytes);
        } catch (IOException e) {
            throw new Damaged();
        }
        if (!ModelFile.hash(plain).equals(hash)) throw new Damaged();
        return ModelFile.read(plain, n -> take(room, taken, n));
    }

    private static Strip strip(Texture texture, byte[] bytes, AtomicLong room, AtomicLong taken) throws IOException {
        // a PNG says its size right after its name; look before it is unpacked
        ByteBuffer png = ByteBuffer.wrap(bytes);
        if (bytes.length < 24 || png.getLong(0) != 0x89504E470D0A1A0AL) throw new IOException("not a PNG");
        long width = png.getInt(16), height = png.getInt(20);
        if (width <= 0 || height <= 0 || width > MAX_SIDE || height > MAX_SIDE) throw new IOException(width + "x" + height);
        long size = 4 * width * height;
        if (!take(room, taken, size)) throw new IOException("no memory left for it");
        if (!fits(png, (8 * width + 2) * (height + 8))) throw new IOException("holds more than its size");
        NativeImage image = NativeImage.read(new ByteArrayInputStream(bytes));
        // without room for the frames between, it jumps from one to the next
        if (!texture.blends() || height % texture.frames() != 0 || height * texture.ticks() > MAX_SIDE || !take(room, taken, size * texture.ticks())) return new Strip(image, texture.frames());
        try (image) {
            return new Strip(blended(image, texture.frames(), texture.ticks()), texture.frames() * texture.ticks());
        } finally {
            take(room, taken, -size);
        }
    }

    /**
     * Whether its pixels unpack to at most {@code most} bytes: what reads it doesn't look before it makes room for them.
     * No also for one that could be read another way than here.
     */
    static boolean fits(ByteBuffer png, long most) {
        Inflater inflater = new Inflater();
        try {
            byte[] out = new byte[1 << 16];
            long all = 0;
            for (int at = 8; at + 12 <= png.capacity(); ) {
                int length = png.getInt(at), type = png.getInt(at + 4);
                if (length < 0 || length > png.capacity() - at - 12 || (type == IHDR) != (at == 8)) return false;
                if (type == IEND) return inflater.finished();
                if (type == IDAT) {
                    inflater.setInput(png.slice(at + 8, length));
                    for (int n; (n = inflater.inflate(out)) > 0; ) if ((all += n) > most) return false;
                } else if (type != IHDR && type != PLTE && (type >> 29 & 1) == 0) return false; // one that changes how it is read
                at += length + 12;
            }
            return false;
        } catch (DataFormatException e) {
            return false;
        } finally {
            inflater.end();
        }
    }

    /** One frame for every tick, each {@code ticks} of them going from one frame of {@code image} to the next. */
    private static NativeImage blended(NativeImage image, int frames, int ticks) {
        int width = image.getWidth(), height = image.getHeight() / frames;
        NativeImage strip = new NativeImage(width, height * frames * ticks, false);
        for (int step = 0; step < frames * ticks; step++) {
            int one = step / ticks * height, two = (step / ticks + 1) % frames * height;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) strip.setPixel(x, step * height + y, mix(image.getPixel(x, one + y), image.getPixel(x, two + y), step % ticks, ticks));
            }
        }
        return strip;
    }

    /** As Minecraft blends its own. */
    static int mix(int a, int b, int part, int of) {
        int mixed = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            mixed |= ((a >> shift & 255) * (of - part) + (b >> shift & 255) * part) / of << shift;
        }
        return mixed;
    }

    private static boolean take(AtomicLong room, AtomicLong taken, long bytes) {
        if (room.get() < bytes) return false;
        room.addAndGet(-bytes);
        taken.addAndGet(bytes);
        return true;
    }

    private void loaded(String key, Unpacked unpacked) {
        loading.remove(key);
        if (unpacked.made instanceof ModelFile file) {
            Model model = models.get(key);
            model.file = file;
            model.bytes = unpacked.bytes;
            model.missing = new HashSet<>();
            for (Texture t : file.textures()) if (!pictures.containsKey(t.key())) model.missing.add(t.key());
            String bad = model.missing.stream().filter(broken::contains).findAny().orElse(null);
            if (bad != null) {
                failed(bad);
                return;
            }
            for (Texture t : file.textures()) if (model.missing.contains(t.key())) load(t.key(), t);
        } else if (unpacked.made instanceof Strip strip) {
            try (NativeImage image = strip.image) {
                Identifier id = Identifier.fromNamespaceAndPath("sneakyav", "model/" + key);
                TextureResources resources = TextureResources.from2dImage(() -> "SneakyAV model", image);
                Minecraft.getInstance().getTextureManager().registerProvider(id, new ExternalTextureProvider(resources));
                pictures.put(key, new Picture(id, strip.steps, resources, unpacked.bytes));
            } catch (RuntimeException e) { // no graphics memory left, say
                Warn.warn(LOG, "model", "SneakyAV: a model can't be used; the server goes on sending its parts: {}", e);
                room.addAndGet(unpacked.bytes);
                failed(key);
                return;
            }
        }
        models.forEach((name, model) -> {
            if (model.ready || model.missing == null) return;
            model.missing.remove(key);
            if (!model.missing.isEmpty()) return;
            model.ready = true;
            model.used = ticks;
            send.accept(new ModelMessage.Have(name));
        });
        if (unpacked.made instanceof Strip && models.values().stream().noneMatch(m -> m.file != null && m.file.textures().stream().anyMatch(t -> t.key().equals(key)))) release(key); // of one that failed meanwhile
    }
}
