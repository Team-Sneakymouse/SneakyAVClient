package com.sneakyav.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.sneakyav.client.audio.Config;
import com.sneakyav.client.core.ClockSync;
import com.sneakyav.client.core.Warn;
import com.sneakyav.client.model.ModelLink;
import com.sneakyav.client.net.Payloads;
import com.sneakyav.client.relief.sheet.ItemSheet;
import com.sneakyav.client.video.VideoModule;
import com.sneakyav.client.voice.VoiceClient;
import com.sneakyav.client.voice.VoiceKeys;
import com.sneakyav.protocol.AvProtocol;
import com.sneakyav.protocol.CoreMessage;
import com.sneakyav.protocol.ModelMessage;
import com.sneakyav.protocol.VideoMessage;
import com.sneakyav.protocol.VoiceMessage;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Client half of SneakyAV. One handshake for every module: when the server shows it listens on sneakyav:core, the
 * mod sends HELLO with one entry per module it can run; WELCOME says which ones the server turned on. Then the clock
 * sync starts, and each module handles its own channel. Video, voice and models are modules.
 */
public final class SneakyAVClient implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");

    static final ClockSync CLOCK = new ClockSync();
    static VideoModule video;
    static ModelLink models;
    /** Whether the last WELCOME turned voice on; without it the server's voice messages are ignored. */
    private static boolean voiceOn;
    private static volatile boolean helloSent;
    private static volatile Thread pinger;
    /** Dimension of the level we are in (client thread); a change to another one drops every screen. */
    private static net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension;
    private static final com.sneakyav.client.core.ResetGate RESETS = new com.sneakyav.client.core.ResetGate();

    @Override
    public void onInitializeClient() {
        Config.hasCreatures = true;
        Config.hasVoice = true;
        PayloadTypeRegistry.serverboundPlay().register(Payloads.Core.TYPE, Payloads.Core.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Payloads.Core.TYPE, Payloads.Core.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Payloads.Video.TYPE, Payloads.Video.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Payloads.Video.TYPE, Payloads.Video.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Payloads.Voice.TYPE, Payloads.Voice.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Payloads.Voice.TYPE, Payloads.Voice.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Payloads.Models.TYPE, Payloads.Models.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Payloads.Models.TYPE, Payloads.Models.CODEC);
        VoiceKeys.register();
        VoiceIcon.register();

        video = new VideoModule(CLOCK, m -> send(new Payloads.Video(m.encode())), SneakyAVClient::sendCore, SneakyAVClient::connectedHost);
        video.init(FabricLoader.getInstance().getGameDir().resolve("sneakyav").resolve("natives"));

        models = new ModelLink(FabricLoader.getInstance().getGameDir().resolve("sneakyav").resolve("models"), VideoModule.ALLOWED_HOSTS, m -> send(new Payloads.Models(m.encode())));
        ClientPlayNetworking.registerGlobalReceiver(Payloads.Models.TYPE, (payload, ctx) -> {
            try {
                ModelMessage m = ModelMessage.decode(payload.data());
                if (m != null) models.received(m);
            } catch (Exception e) {
                LOG.debug("SneakyAV: dropped a malformed model message: {}", e.toString());
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(Payloads.Core.TYPE, (payload, ctx) -> receiveCore(payload));
        ClientPlayNetworking.registerGlobalReceiver(Payloads.Video.TYPE, (payload, ctx) -> {
            try {
                VideoMessage m = VideoMessage.decode(payload.data());
                if (m != null) video.receive(m);
            } catch (Exception e) {
                LOG.debug("SneakyAV: dropped a malformed video message: {}", e.toString());
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(Payloads.Voice.TYPE, (payload, ctx) -> receiveVoice(payload));
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            server(); // on every join, so an address never waits for a later connection
            RESETS.newSession(); // a RESET put off from before this play phase doesn't apply to it
            dimension = client.level == null ? null : client.level.dimension();
            if (ClientPlayNetworking.canSend(Payloads.Core.TYPE)) hello();
        });
        ServerboundPlayChannelEvents.REGISTER.register((handler, sender, client, channels) -> {
            // on the client thread, and only if that connection is still the one we are on
            if (channels.contains(Payloads.Core.TYPE.id())) client.execute(() -> {
                if (client.getConnection() == handler) hello();
            });
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            RESETS.newSession();
            dimension = null;
            reset();
            video.disconnected();
        }));
        // a new configuration phase on the same connection (a proxy moving us to another server, even into the same
        // dimension): nothing of the old server's session is kept; the new one gets HELLO when play starts again
        ClientConfigurationConnectionEvents.INIT.register((handler, client) -> client.execute(() -> {
            RESETS.newSession();
            dimension = null;
            reset();
            video.disconnected();
        }));
        // another world on the same connection: its screens are gone (the server sends the new world's). A respawn in
        // the same dimension keeps them: the server doesn't send them again then
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((client, level) -> {
            var now = level.dimension();
            if (dimension != null && !dimension.equals(now)) video.clear();
            dimension = now;
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> ItemSheet.tick());
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            video.tick();
            models.setWanted(Config.creatures);
            models.tick();
        });
        LevelExtractionEvents.END_EXTRACTION.register(ctx -> {
            var cam = ctx.levelState().cameraRenderState;
            Minecraft mc = Minecraft.getInstance();
            video.frame(cam.pos, cam.cullFrustum, mc.options.fov().get(), mc.getWindow().getHeight());
        });
        LevelRenderEvents.COLLECT_SUBMITS.register(ctx -> {
            var camera = ctx.levelState().cameraRenderState;
            video.submit(ctx.submitNodeCollector(), ctx.poseStack(), camera.pos);
            models.submit(ctx.submitNodeCollector(), ctx.poseStack(), camera.pos, camera.cullFrustum);
        });
    }

    /** What throws shadows with a shader pack: {@code camera} is where the frame is seen from, {@code frustum} what the sun sees. */
    public static void shadows(SubmitNodeCollector collector, PoseStack stack, Vec3 camera, Frustum frustum) {
        if (models != null) models.submit(collector, stack, camera, frustum);
    }

    /** HELLO, once per session; marked sent only once it really went out (else the next chance tries again). */
    private static void hello() {
        if (helloSent) return;
        List<CoreMessage.Module> modules = new ArrayList<>();
        CoreMessage.Module v = video.handshake();
        if (v != null) modules.add(v);
        modules.add(new CoreMessage.Module(VoiceMessage.MODULE, VoiceMessage.VERSION, 0, List.of()));
        modules.add(new CoreMessage.Module(ModelMessage.MODULE, ModelMessage.VERSION, 0, List.of()));
        String version = FabricLoader.getInstance().getModContainer("sneakyavclient")
                .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
        helloSent = send(new Payloads.Core(new CoreMessage.Hello(AvProtocol.VERSION, version, modules).encode()));
    }

    private static void receiveCore(Payloads.Core payload) {
        try {
            switch (CoreMessage.decode(payload.data())) {
                case CoreMessage.Pong p -> CLOCK.sample(p.clientNanos(), p.serverNanos(), payload.receivedNanos());
                case CoreMessage.Reset r -> serverReset(); // the server's plugin started (again): start over
                case CoreMessage.Welcome w -> {
                    // only a WELCOME of our protocol, turning on the video module of our version, turns it on
                    CoreMessage.Module vm = w.protocol() == AvProtocol.VERSION ? w.module(VideoMessage.MODULE) : null;
                    video.setEnabled(vm != null && vm.version() == VideoMessage.VERSION);
                    CoreMessage.Module voice = w.protocol() == AvProtocol.VERSION ? w.module(VoiceMessage.MODULE) : null;
                    voiceOn = voice != null && voice.version() == VoiceMessage.VERSION;
                    if (!voiceOn) VoiceClient.get().disconnected();
                    CoreMessage.Module model = w.protocol() == AvProtocol.VERSION ? w.module(ModelMessage.MODULE) : null;
                    models.setEnabled(model != null && model.version() == ModelMessage.VERSION);
                    Warn.info(LOG, "welcome", "SneakyAV: server {} (protocol {}) turned on {}", Warn.text(w.serverVersion()),
                            w.protocol(), Warn.text(w.modules().stream().map(m -> m.id() + " " + m.version()).toList()));
                    if (w.protocol() == AvProtocol.VERSION) startClock();
                }
                case null, default -> { }
            }
        } catch (Exception e) {
            LOG.debug("SneakyAV: dropped a malformed core message: {}", e.toString());
        }
    }

    /**
     * Clock sync: a burst of pings now, then one every 5 s; the lowest round trip of the last 16 wins. The timer thread
     * only waits: each ping is sent on the client thread, and only while this timer is current and the connection is
     * the one it started on.
     */
    private static void startClock() {
        if (pinger != null) return;
        CLOCK.reset();
        Minecraft mc = Minecraft.getInstance();
        Object connection = mc.getConnection();
        if (connection == null) return;
        Thread t = Thread.ofVirtual().name("sneakyav-clock").unstarted(() -> {
            Thread me = Thread.currentThread();
            try {
                for (int i = 0; pinger == me; i++) {
                    mc.execute(() -> {
                        if (pinger == me && mc.getConnection() == connection) sendCore(new CoreMessage.Ping(System.nanoTime()));
                    });
                    Thread.sleep(i < 8 ? 100 : 5000);
                }
            } catch (InterruptedException ignored) {
            }
        });
        pinger = t;
        t.start();
    }

    /** RESET, paced by {@link #RESETS} so a server can't make the client tear down and rebuild in a loop. */
    private static void serverReset() {
        long wait = RESETS.arrived(System.nanoTime());
        if (wait == 0) {
            reset();
            hello();
        } else if (wait > 0) {
            int session = RESETS.session();
            Thread.ofVirtual().name("sneakyav-reset").start(() -> {
                try {
                    Thread.sleep(wait / 1_000_000 + 1);
                } catch (InterruptedException e) {
                    return;
                }
                Minecraft.getInstance().execute(() -> {
                    if (!RESETS.due(session, System.nanoTime())) return;
                    reset();
                    hello();
                });
            });
        }
    }

    private static void reset() {
        helloSent = false;
        Thread t = pinger;
        pinger = null;
        if (t != null) t.interrupt();
        CLOCK.reset();
        video.setEnabled(false);
        models.setEnabled(false);
        voiceOn = false;
        VoiceClient.get().disconnected();
    }

    private static final int MOST_VOICE_WAITING = 10;
    private static final java.util.concurrent.atomic.AtomicInteger VOICE_WAITING = new java.util.concurrent.atomic.AtomicInteger();

    private static void receiveVoice(Payloads.Voice payload) {
        if (!voiceOn) return;
        try {
            VoiceMessage m = VoiceMessage.decode(payload.data());
            if (m instanceof VoiceMessage.Offer offer) {
                Minecraft mc = Minecraft.getInstance();
                Object connection = mc.getConnection();
                // from voice threads as well: on the client thread, and only while that server is the one we're on
                VoiceClient.get().offered(offer, server(), connectedHost(), VideoModule.ALLOWED_HOSTS, message -> {
                    // voice that can't go out now is no use later: while the game hangs, only the last bit waits
                    boolean voice = message instanceof VoiceMessage.Frame;
                    if (voice && VOICE_WAITING.incrementAndGet() > MOST_VOICE_WAITING) {
                        VOICE_WAITING.decrementAndGet();
                        return;
                    }
                    mc.execute(() -> {
                        if (voice) VOICE_WAITING.decrementAndGet();
                        if (mc.getConnection() == connection) send(new Payloads.Voice(message.encode()));
                    });
                });
                VoiceKeys.welcome();
            } else if (m != null) VoiceClient.get().received(m);
        } catch (Exception e) {
            LOG.debug("SneakyAV: dropped a voice message: {}", e.toString());
        }
    }

    static void sendCore(CoreMessage m) {
        send(new Payloads.Core(m.encode()));
    }

    /** Sends {@code payload} if the server listens for it now; whether it went out. */
    private static boolean send(net.minecraft.network.protocol.common.custom.CustomPacketPayload payload) {
        if (Minecraft.getInstance().getConnection() == null || !ClientPlayNetworking.canSend(payload.type())) return false;
        ClientPlayNetworking.send(payload);
        return true;
    }

    private static String server() {
        var connection = Minecraft.getInstance().getConnection();
        return ServerIdentity.of(connection == null ? null : connection.getConnection());
    }

    private static String connectedHost() {
        var conn = Minecraft.getInstance().getConnection();
        if (conn == null) return "";
        SocketAddress a = conn.getConnection().getRemoteAddress();
        return a instanceof InetSocketAddress i && i.getAddress() != null ? i.getAddress().getHostAddress() : "";
    }
}
