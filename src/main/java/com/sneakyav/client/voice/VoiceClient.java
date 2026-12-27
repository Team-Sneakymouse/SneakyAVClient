package com.sneakyav.client.voice;

import com.sneakyav.client.audio.AudioType;
import com.sneakyav.client.audio.Ears;
import com.sneakyav.client.audio.Speaker;
import com.sneakyav.protocol.VoiceMessage;
import com.sneakyav.protocol.VoicePacket;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.GeneralSecurityException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Our own voice chat: the microphone's thread, the connection to the server and the player. The microphone is open only
 * while it's needed: connected to a server where the player turned it on and not muted, or while the player looks at its
 * settings. Nothing is sent to a server where they never did.
 */
public final class VoiceClient {
    private static final Logger LOG = LoggerFactory.getLogger("SneakyAV");
    private static VoiceClient instance;

    final VoiceSettings settings;
    final MicTest test = new MicTest();
    private final VoicePlayer player;
    private final Map<Integer, UUID> speakers = new ConcurrentHashMap<>();
    private volatile VoiceLink link;
    private volatile VoiceMessage.Rules rules;
    private Consumer<VoiceMessage> game;
    private volatile String server = "";

    /** Keys held now. */
    volatile boolean talkKey, whisperKey, shoutKey;
    /** The microphone's settings are on screen: it is on for its level, but nothing of it is sent for that. */
    volatile boolean watched;
    /** The last frame's level in dB, after the player's volume. */
    volatile float level = Level.SILENT;
    volatile boolean talking, noMicrophone;

    public static synchronized VoiceClient get() {
        if (instance == null) {
            VoiceSettings settings = new VoiceSettings(FabricLoader.getInstance().getConfigDir().resolve("sneakyavclient-voice.properties"));
            settings.load();
            instance = new VoiceClient(settings);
        }
        return instance;
    }

    private VoiceClient(VoiceSettings settings) {
        this.settings = settings;
        player = new VoicePlayer(new Game());
        Thread.ofPlatform().daemon().name("SneakyAV microphone").start(this::microphone);
    }

    /** Whether this server has our voice chat and we are on it. */
    public boolean connected() {
        return link != null;
    }

    /** For the settings: how voice travels. */
    String connection() {
        VoiceLink l = link;
        return l == null ? "not connected" : l.overUdp() ? "connected" : "connected through the game (more delay)";
    }

    /** What the server lets us do; before it has said, nothing. */
    boolean may(int flag) {
        VoiceMessage.Rules r = rules;
        return r != null && r.has(flag);
    }

    /**
     * The server starts voice (again). {@code server} is the address the game connected to, empty if unknown, {@code address} where the game is
     * connected, {@code allowed} the other hosts the player accepts. Client thread, like the next two.
     */
    public void offered(VoiceMessage.Offer offer, String server, String address, Set<String> allowed, Consumer<VoiceMessage> game)
            throws GeneralSecurityException {
        disconnected();
        this.game = game;
        this.server = server;
        link = new VoiceLink(offer, address, allowed, game, player::heard);
        sendState();
        LOG.info("SneakyAV voice: connecting");
    }

    public void received(VoiceMessage message) {
        switch (message) {
            case VoiceMessage.Rules r -> rules = r;
            case VoiceMessage.Speaker s -> speakers.put(s.id(), s.player());
            case VoiceMessage.Frame f -> {
                VoiceLink l = link;
                if (l != null) l.receive(f.packet(), f.packet().length);
            }
            default -> { }
        }
    }

    public void disconnected() {
        VoiceLink l = link;
        link = null;
        rules = null;
        speakers.clear();
        if (l != null) l.close();
    }

    /** Whether the player turned the microphone on here and hasn't muted it. */
    public boolean microphoneOn() {
        return !settings.muted && settings.servers.contains(server);
    }

    /** The player's own choice only: turning it on here is what lets this server hear them. */
    public void microphoneOn(boolean on) {
        if (on && link != null && !server.isEmpty()) {
            Set<String> servers = new HashSet<>(settings.servers);
            servers.add(server);
            settings.servers = Set.copyOf(servers);
        }
        settings.muted = !on;
        changed();
    }

    /** Whether the player's voice is being sent now. */
    public boolean talking() {
        return talking;
    }

    /** Whether the player never turned the microphone on here. */
    public boolean newHere() {
        return !settings.servers.contains(server);
    }

    public boolean deafened() {
        return settings.deafened;
    }

    public void deafened(boolean deafened) {
        settings.deafened = deafened;
        changed();
    }

    private void changed() {
        settings.save();
        if (link != null) sendState();
    }

    private void sendState() {
        game.accept(new VoiceMessage.State((microphoneOn() ? 0 : VoiceMessage.MUTED) | (settings.deafened ? VoiceMessage.DEAFENED : 0)));
    }

    private boolean maySend() {
        return link != null && microphoneOn() && may(VoiceMessage.MAY_TALK) && test.state() == MicTest.State.OFF;
    }

    private void microphone() {
        MicInput input = null;
        String name = null;
        short[] frame = new short[VoicePacket.FRAME_SAMPLES];
        MicChain chain = new MicChain(mic -> {
            VoiceLink l = link;
            if (l != null) l.send(mic);
        });
        while (true) {
            try {
                boolean wanted = watched || test.state() == MicTest.State.RECORDING || maySend();
                if (input != null && (!wanted || !settings.microphone.equals(name))) {
                    input.close();
                    input = null;
                }
                if (!wanted) {
                    quiet(chain);
                    Thread.sleep(50);
                    continue;
                }
                if (input == null) {
                    name = settings.microphone;
                    input = MicInput.open(name);
                    noMicrophone = input == null;
                    if (input == null) {
                        quiet(chain);
                        Thread.sleep(2000);
                        continue;
                    }
                }
                if (!input.read(frame)) { // unplugged: the default one, or this one when it's back
                    input.close();
                    input = null;
                    continue;
                }
                MicChain.amplify(frame, settings.micVolume);
                level = Level.of(frame);
                List<short[]> recorded = test.record(frame);
                if (recorded != null) player.playBack(recorded, test::played);
                if (maySend()) {
                    boolean special = whisperKey || shoutKey;
                    int mode = whisperKey ? VoicePacket.WHISPER : shoutKey && may(VoiceMessage.MAY_SHOUT) ? VoicePacket.SHOUT : VoicePacket.NORMAL;
                    chain.frame(frame, settings.pushToTalk ? talkKey || special : null, settings.threshold, mode);
                } else chain.silence();
                talking = chain.talking();
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException | LinkageError e) { // no sound system yet, or it went: again later
                LOG.warn("SneakyAV voice: microphone trouble: {}", e.toString());
                try {
                    if (input != null) input.close();
                    Thread.sleep(2000);
                } catch (InterruptedException stop) {
                    return;
                } catch (RuntimeException already) {
                    // it can't be closed either
                }
                input = null;
            }
        }
    }

    private void quiet(MicChain chain) {
        chain.silence();
        talking = false;
        level = Level.SILENT;
    }

    private final class Game implements VoicePlayer.Surroundings {
        @Override
        public float[] ears() {
            Ears.Pose e = Ears.now();
            if (e == null) return null;
            var at = e.position();
            var f = e.forward();
            var u = e.up();
            return new float[]{(float) at.x, (float) at.y, (float) at.z, f.x(), f.y(), f.z(), u.x(), u.y(), u.z()};
        }

        @Override
        public String device() {
            return Minecraft.getInstance().options.soundDevice().get();
        }

        @Override
        public AudioType audioType() {
            return AudioType.NORMAL;
        }

        @Override
        public float volume(int speaker) {
            return settings.deafened ? 0 : settings.volume;
        }

        @Override
        public Speaker open(String device, AudioType type) {
            return Speaker.open(device, type);
        }
    }
}
