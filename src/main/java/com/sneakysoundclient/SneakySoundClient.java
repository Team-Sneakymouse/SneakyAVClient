package com.sneakysoundclient;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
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
public final class SneakySoundClient implements ClientModInitializer {

    public static final String MOD_ID = "sneakysoundclient";
    public static final Logger LOGGER = LoggerFactory.getLogger("SneakySoundClient");
    public static final int PROTOCOL = 1;

    // Serverbound types
    static final int HELLO = 0, PING = 1, WANT = 2, HAVE = 3, VOCAL = 4;
    // Clientbound types
    static final int WELCOME = 0, PONG = 1, OFFER = 2, CHUNK = 3, PLAY = 4, STOP = 5;

    public static final Clock CLOCK = new Clock();
    public static FileCache cache;

    private static volatile boolean welcomed;
    private static int fastPings;
    private static long nextPingNanos;

    @Override
    public void onInitializeClient() {
        Config.load();
        cache = new FileCache(FabricLoader.getInstance().getGameDir().resolve("sneakysendsound-cache"), new MusicFolders(Config.musicFolders));

        PayloadTypeRegistry.serverboundPlay().register(SoundPayload.TYPE, SoundPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SoundPayload.TYPE, SoundPayload.CODEC);
        ClientPlayNetworking.registerGlobalReceiver(SoundPayload.TYPE, (payload, context) -> receive(payload.data()));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            welcomed = false;
            CLOCK.reset();
            String version = FabricLoader.getInstance().getModContainer(MOD_ID)
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
            send(HELLO, out -> {
                out.writeInt(PROTOCOL);
                out.writeUTF(version);
            });
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            welcomed = false;
            Playback.stopAll();
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> tickPing());
    }

    /** PING every 2 s, plus 5 quick ones (100 ms apart) right after WELCOME. */
    private static void tickPing() {
        if (!welcomed) return;
        long now = System.nanoTime();
        if (now < nextPingNanos) return;
        send(PING, out -> out.writeLong(System.nanoTime()));
        if (fastPings > 0) {
            fastPings--;
            nextPingNanos = now + 100_000_000L;
        } else {
            nextPingNanos = now + 2_000_000_000L;
        }
    }

    private static void receive(byte[] data) {
        if (data.length == 0) return;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            switch (in.readUnsignedByte()) {
                case WELCOME -> {
                    int protocol = in.readInt();
                    LOGGER.info("SneakySendSound server says WELCOME (protocol {})", protocol);
                    welcomed = true;
                    fastPings = 5;
                    nextPingNanos = 0;
                }
                case PONG -> CLOCK.onPong(in.readLong(), in.readLong());
                case OFFER -> cache.offer(in.readUTF(), in.readLong(), in.readUTF());
                case CHUNK -> {
                    String hash = in.readUTF();
                    int index = in.readInt();
                    int count = in.readInt();
                    byte[] bytes = new byte[in.readInt()];
                    in.readFully(bytes);
                    cache.chunk(hash, index, count, bytes);
                }
                case PLAY -> Playback.start(in.readLong(), in.readUTF(), in.readLong(), in.readLong(),
                        in.readFloat(), in.readBoolean());
                case STOP -> Playback.stop(in.readLong());
                default -> { } // unknown types are ignored
            }
        } catch (IOException e) {
            LOGGER.warn("Bad sneakysendsound message: {}", e.toString());
        }
    }

    public interface Writer {
        void write(DataOutputStream out) throws IOException;
    }

    /** Sends one serverbound message; safe from any thread (hops to the client thread). */
    public static void send(int type, Writer writer) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(type);
            writer.write(out);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        SoundPayload payload = new SoundPayload(bytes.toByteArray());
        Minecraft.getInstance().execute(() -> {
            // No canSend() check: a Bukkit server may not announce the channel before our HELLO
            if (Minecraft.getInstance().getConnection() != null) ClientPlayNetworking.send(payload);
        });
    }

    static void sendHash(int type, String hash) {
        send(type, out -> out.writeUTF(hash));
    }
}
