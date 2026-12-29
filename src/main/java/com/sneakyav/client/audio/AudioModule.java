package com.sneakyav.client.audio;

import com.sneakyav.client.audio.voice.SvcReflection;
import com.sneakyav.client.audio.voice.VoiceChat;
import com.sneakyav.client.relief.FreedMemory;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Entry point: channel registration, message dispatch and the PING schedule. See docs/companion-protocol.md. */
public final class AudioModule implements ClientModInitializer {

    public static final String MOD_ID = "sneakyavclient";
    public static final Logger LOGGER = LoggerFactory.getLogger("SneakyAVClient");
    public static final int PROTOCOL = 1;
    /**
     * Sent after the version in HELLO (servers before these ignore the extra bytes): {@link #RESTARTS_DOWNLOADS},
     * {@link #HAVE_AFTER_DOWNLOAD}, {@link #PLAY_REPORTS}, {@link #PLAYS_VOICES} and {@link #SHOWS_NAMES}.
     */
    public static final int FEATURES = 31;
    /** A download whose chunk count changes starts over, so the server may use any chunk size. */
    public static final int RESTARTS_DOWNLOADS = 1;
    /** HAVE is sent once a downloaded file is verified and stored, so the server knows it has arrived. */
    public static final int HAVE_AFTER_DOWNLOAD = 2;
    /** A karaoke play says STARTED once its track is audible, or FAILED, so the server mutes the singer at the right time. */
    public static final int PLAY_REPORTS = 4;
    /** Voices can be handed over from voice chat to this mod ({@link VoiceEngine}), once it says ENGINE (ready). */
    public static final int PLAYS_VOICES = 8;
    /** The players' list shows character names: without this the server sends no NAMES. */
    public static final int SHOWS_NAMES = 16;

    // Serverbound types
    static final int HELLO = 0, PING = 1, WANT = 2, HAVE = 3, VOCAL = 4, STARTED = 5, FAILED = 6, VOICE_STATE = 7, ENGINE = 8;
    // Clientbound types
    static final int WELCOME = 0, PONG = 1, OFFER = 2, CHUNK = 3, PLAY = 4, STOP = 5, VOICES = 6, NAMES = 7;

    public static final Clock CLOCK = new Clock();
    public static FileCache cache;
    static final VoiceEngine VOICES_ENGINE = new VoiceEngine(new GameSurroundings());

    private static volatile boolean welcomed;
    private static int fastPings;
    private static final int HELLO_TRIES = 30;
    /** No PONG for this long after WELCOME: the server forgot us (a plugin reload), so HELLO again. */
    private static final long PONG_TIMEOUT_NANOS = 10_000_000_000L;
    private static int helloTries;
    private static long nextHelloNanos;
    private static long nextPingNanos;
    private static volatile long lastPongNanos;

    @Override
    public void onInitializeClient() {
        Config.load();
        cache = new FileCache(FabricLoader.getInstance().getGameDir().resolve("sneakysendsound-cache"), new MusicFolders(Config.musicFolders),
                AudioModule::sendHashOn);

        PayloadTypeRegistry.serverboundPlay().register(SoundPayload.TYPE, SoundPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SoundPayload.TYPE, SoundPayload.CODEC);
        ClientPlayNetworking.registerGlobalReceiver(SoundPayload.TYPE, (payload, context) -> receive(payload));
        PayloadTypeRegistry.serverboundPlay().register(VideoLimit.Payload.TYPE, VideoLimit.Payload.CODEC);
        ServerboundPlayChannelEvents.REGISTER.register((handler, sender, client, channels) -> {
            if (channels.contains(VideoLimit.Payload.TYPE.id())) client.execute(VideoLimit::send);
        });

        // HELLO in configuration too, so a server that knows it sees the mod before the player joins. Old servers ignore
        // it; the play-phase HELLO below still covers them.
        PayloadTypeRegistry.serverboundConfiguration().register(SoundPayload.TYPE, SoundPayload.CODEC);
        ClientConfigurationConnectionEvents.START.register((handler, client) -> {
            try {
                ClientConfigurationNetworking.send(new SoundPayload(helloBytes()));
            } catch (RuntimeException e) {
                LOGGER.debug("No configuration HELLO: {}", e.toString());
            }
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            welcomed = false;
            CLOCK.reset();
            helloTries = HELLO_TRIES;
            nextHelloNanos = 0;
            CharacterNames.LIVE.clear(); // now, before any NAMES of this session is read
            client.execute(Meters.LIVE::clear);
            client.execute(AudioScreen.RETURN::forget);
            client.execute(VideoLimit::send);
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            welcomed = false;
            try {
                Playback.stopAll();
                Karaoke.reset();
            } finally {
                cache.clearPartials(); // whatever the plays did: no half-download goes on to the next server
                VOICES_ENGINE.disconnected();
                client.execute(CharacterNames.LIVE::clear); // after whatever NAMES was still to be read
                client.execute(Meters.LIVE::clear);
                client.execute(MixerVolumes::flush);
                client.execute(AudioScreen.RETURN::forget);
            }
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            MixerVolumes.flush();
            Config.saveKaraokeLatency();
            VOICES_ENGINE.end();
            HeardSliders.live().save(null); // after the last voice that could add one
            cache.close();
        });
        ClientTickEvents.END_CLIENT_TICK.register(FreedMemory::tick);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            tickPing();
            GameSurroundings.tick(VOICES_ENGINE);
            VoiceChat voice = VoiceChat.get();
            if (voice == null) return;
            boolean theirs = voice.isOwnScreen(client.gui.screen());
            if (client.player != null) MixerVolumes.tick(theirs);
            HeardSliders.live().save(System.nanoTime());
            if (AudioScreen.RETURN.closed(client.gui.screen(), theirs) && client.player != null) client.gui.setScreen(new AudioScreen());
        });
        HeardSliders.live(); // read here, not on voice chat's sound thread
        if (FabricLoader.getInstance().isModLoaded("voicechat")) VoiceChat.set(new SvcReflection());
        AudioKey.register();
        VOICES_ENGINE.begin();
    }

    /** Sound on a server's slider reached the player. Any thread. */
    public static void heard(String slider) {
        HeardSliders.live().add(slider);
    }

    /** Whether this server has the plugin and has answered. */
    static boolean connected() {
        return welcomed && Minecraft.getInstance().getConnection() != null;
    }

    /**
     * HELLO every second until WELCOME arrives (at most {@link #HELLO_TRIES}): a Paper server drops what it sends on a
     * channel before the client has registered it, which can be just after joining. Then PING every 2 s, plus 5 quick
     * ones (100 ms apart) after WELCOME. If PONGs stop, the server lost track of us: HELLO again, as many times.
     */
    private static void tickPing() {
        long now = System.nanoTime();
        if (welcomed && now - lastPongNanos > PONG_TIMEOUT_NANOS) {
            LOGGER.info("No PONG from the SneakySendSound server for {} s: saying HELLO again", PONG_TIMEOUT_NANOS / 1_000_000_000L);
            VOICES_ENGINE.disconnected(); // nobody is left to stop them
            welcomed = false;
            helloTries = HELLO_TRIES;
            nextHelloNanos = 0;
        }
        if (!welcomed) {
            if (helloTries > 0 && now >= nextHelloNanos) {
                helloTries--;
                nextHelloNanos = now + 1_000_000_000L;
                sendHello();
            }
            return;
        }
        if (now < nextPingNanos) return;
        send(new SoundPayload(bytes(PING, out -> out.writeLong(System.nanoTime()))));
        if (fastPings > 0) {
            fastPings--;
            nextPingNanos = now + 100_000_000L;
        } else {
            nextPingNanos = now + 2_000_000_000L;
        }
    }

    private static void sendHello() {
        send(new SoundPayload(helloBytes()));
    }

    private static byte[] helloBytes() {
        return helloBytes(FabricLoader.getInstance().getModContainer(MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("unknown"));
    }

    /** HELLO: the same bytes in the configuration and play phases. */
    static byte[] helloBytes(String version) {
        return bytes(HELLO, out -> {
            out.writeInt(PROTOCOL);
            out.writeUTF(version);
            out.writeInt(FEATURES);
        });
    }

    /** A message from the server, on the client thread. Nothing in one, however broken, gets past this. */
    private static void receive(SoundPayload payload) {
        byte[] data = payload.data();
        if (data.length == 0) return;
        Object connection = Minecraft.getInstance().getConnection();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            switch (in.readUnsignedByte()) {
                case WELCOME -> {
                    int protocol = in.readInt();
                    if (welcomed) { // a repeat, after the channel was registered: not a sign of life
                        VOICES_ENGINE.asked(connection);
                        return;
                    }
                    lastPongNanos = System.nanoTime();
                    LOGGER.info("SneakySendSound server says WELCOME (protocol {})", protocol);
                    welcomed = true;
                    fastPings = 5;
                    nextPingNanos = 0;
                    VOICES_ENGINE.welcomed(connection);
                }
                case PONG -> {
                    long clientNanos = in.readLong();
                    long serverNanos = in.readLong();
                    lastPongNanos = System.nanoTime(); // only once it read whole
                    CLOCK.onPong(clientNanos, serverNanos, payload.receivedNanos());
                }
                case OFFER -> cache.offer(in.readUTF(), in.readLong(), in.readUTF(), connection);
                case CHUNK -> {
                    Chunk chunk = readChunk(in);
                    if (chunk != null) cache.chunk(chunk.hash, chunk.index, chunk.count, chunk.data, connection);
                }
                case PLAY -> Playback.start(in.readLong(), in.readUTF(), in.readLong(), in.readLong(),
                        in.readFloat(), in.readBoolean(), connection, payload.receivedNanos());
                case STOP -> Playback.stop(in.readLong());
                case VOICES -> VOICES_ENGINE.operations(VoiceOps.read(in), connection);
                case NAMES -> CharacterNames.LIVE.read(in);
                default -> { } // unknown types are ignored
            }
        } catch (Exception e) {
            LOGGER.warn("Bad sneakysendsound message: {}", e.toString());
        }
    }

    record Chunk(String hash, int index, int count, byte[] data) {
    }

    /** A CHUNK after its type byte, or null if its length is negative, too big or more than the message holds. */
    static Chunk readChunk(DataInputStream in) throws IOException {
        String hash = in.readUTF();
        int index = in.readInt();
        int count = in.readInt();
        int length = in.readInt();
        if (length < 0 || length > FileCache.MAX_CHUNK_BYTES || length > in.available()) {
            LOGGER.warn("Bad sneakysendsound CHUNK: {} bytes", length);
            return null;
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new Chunk(hash, index, count, bytes);
    }

    public interface Writer {
        void write(DataOutputStream out) throws IOException;
    }

    private static void send(SoundPayload payload) {
        Minecraft.getInstance().execute(() -> {
            // No canSend() check: a Bukkit server may not announce the channel before our HELLO
            if (Minecraft.getInstance().getConnection() != null) ClientPlayNetworking.send(payload);
        });
    }

    /** A message: the type byte, then what {@code writer} writes. */
    static byte[] bytes(int type, Writer writer) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(type);
            writer.write(out);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return bytes.toByteArray();
    }

    /** HAVE or WANT, only on {@code connection}. */
    static void sendHashOn(Object connection, int type, String hash) {
        sendOn(connection, bytes(type, out -> out.writeUTF(hash)));
    }

    /**
     * A message for the server on {@code connection} only, from any thread: an answer worked out elsewhere must not
     * reach the next server after a disconnect or a transfer.
     */
    static void sendOn(Object connection, byte[] message) {
        sendOn(connection, message, () -> true);
    }

    /**
     * As {@link #sendOn(Object, byte[])}, and only if {@code still} says so when it goes. {@code still} is asked every
     * time, on the connection or not, so whoever queued the message knows it's settled.
     */
    static void sendOn(Object connection, byte[] message, java.util.function.BooleanSupplier still) {
        SoundPayload payload = new SoundPayload(message);
        Minecraft.getInstance().execute(() -> {
            boolean go = still.getAsBoolean();
            if (go && connection != null && Minecraft.getInstance().getConnection() == connection) ClientPlayNetworking.send(payload);
        });
    }
}
