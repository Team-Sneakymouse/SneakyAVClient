package com.sneakysoundclient;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationNetworking;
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
    /**
     * Sent after the version in HELLO (servers before these ignore the extra bytes): {@link #RESTARTS_DOWNLOADS} and
     * {@link #HAVE_AFTER_DOWNLOAD}.
     */
    public static final int FEATURES = 3;
    /** A download whose chunk count changes starts over, so the server may use any chunk size. */
    public static final int RESTARTS_DOWNLOADS = 1;
    /** HAVE is sent once a downloaded file is verified and stored, so the server knows it has arrived. */
    public static final int HAVE_AFTER_DOWNLOAD = 2;

    // Serverbound types
    static final int HELLO = 0, PING = 1, WANT = 2, HAVE = 3, VOCAL = 4;
    // Clientbound types
    static final int WELCOME = 0, PONG = 1, OFFER = 2, CHUNK = 3, PLAY = 4, STOP = 5;

    public static final Clock CLOCK = new Clock();
    public static FileCache cache;

    private static volatile boolean welcomed;
    private static int fastPings;
    private static final int HELLO_TRIES = 30;
    private static int helloTries;
    private static long nextHelloNanos;
    private static long nextPingNanos;

    @Override
    public void onInitializeClient() {
        Config.load();
        cache = new FileCache(FabricLoader.getInstance().getGameDir().resolve("sneakysendsound-cache"), new MusicFolders(Config.musicFolders),
                SneakySoundClient::sendHashOn);

        PayloadTypeRegistry.serverboundPlay().register(SoundPayload.TYPE, SoundPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SoundPayload.TYPE, SoundPayload.CODEC);
        ClientPlayNetworking.registerGlobalReceiver(SoundPayload.TYPE, (payload, context) -> receive(payload));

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
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            welcomed = false;
            Playback.stopAll();
            cache.clearPartials();
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> tickPing());
    }

    /**
     * HELLO every second until WELCOME arrives: a Paper server drops what it sends on a channel before the client has
     * registered it, which can be just after joining. Then PING every 2 s, plus 5 quick ones (100 ms apart) after WELCOME.
     */
    private static void tickPing() {
        long now = System.nanoTime();
        if (!welcomed) {
            if (helloTries > 0 && now >= nextHelloNanos) {
                helloTries--;
                nextHelloNanos = now + 1_000_000_000L;
                sendHello();
            }
            return;
        }
        if (now < nextPingNanos) return;
        send(PING, out -> out.writeLong(System.nanoTime()));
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

    private static void receive(SoundPayload payload) {
        byte[] data = payload.data();
        if (data.length == 0) return;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            switch (in.readUnsignedByte()) {
                case WELCOME -> {
                    int protocol = in.readInt();
                    if (welcomed) return; // a repeat, after the channel was registered
                    LOGGER.info("SneakySendSound server says WELCOME (protocol {})", protocol);
                    welcomed = true;
                    fastPings = 5;
                    nextPingNanos = 0;
                }
                case PONG -> CLOCK.onPong(in.readLong(), in.readLong(), payload.receivedNanos());
                case OFFER -> cache.offer(in.readUTF(), in.readLong(), in.readUTF(), Minecraft.getInstance().getConnection());
                case CHUNK -> {
                    String hash = in.readUTF();
                    int index = in.readInt();
                    int count = in.readInt();
                    byte[] bytes = new byte[in.readInt()];
                    in.readFully(bytes);
                    cache.chunk(hash, index, count, bytes, Minecraft.getInstance().getConnection());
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
        send(new SoundPayload(bytes(type, writer)));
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

    /**
     * HAVE or WANT, only on {@code connection}: an answer worked out on the IO thread must not reach the next server
     * after a disconnect or a transfer.
     */
    static void sendHashOn(Object connection, int type, String hash) {
        SoundPayload payload = new SoundPayload(bytes(type, out -> out.writeUTF(hash)));
        Minecraft.getInstance().execute(() -> {
            if (connection != null && Minecraft.getInstance().getConnection() == connection) ClientPlayNetworking.send(payload);
        });
    }
}
