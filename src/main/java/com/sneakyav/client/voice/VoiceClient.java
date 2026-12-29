package com.sneakyav.client.voice;

import com.sneakyav.client.audio.AudioType;
import com.sneakyav.client.audio.Ears;
import com.sneakyav.client.audio.Speaker;
import com.sneakyav.client.audio.voice.PlayerVolumes;
import com.sneakyav.protocol.VoiceMessage;
import com.sneakyav.protocol.VoicePacket;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.sounds.SoundSource;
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
    private final VoicePlayers players = new VoicePlayers(this);
    private final Map<Integer, UUID> speakers = new ConcurrentHashMap<>();
    private volatile VoiceLink link;
    private volatile VoiceMessage.Rules rules;
    private Consumer<VoiceMessage> game;
    private volatile String server = "";
    /** Each offer costs a thread and maybe a name lookup: a few at once are normal, many are a server gone wrong. */
    private final Pace offers = new Pace(5, 5_000_000_000L);
    /** Nothing is sent for this long after a microphone test, while its last sound fades from the speakers. */
    private static final long AFTER_TEST = 300_000_000L;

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

    /** Minecraft's Master Volume, 0 to 1. Voices follow it, but none of its other sliders. Any thread. */
    static float master() {
        return Minecraft.getInstance().options.getSoundSourceVolume(SoundSource.MASTER);
    }

    /** The other players and their volumes, for the audio menu. */
    public PlayerVolumes players() {
        return players;
    }

    /** Whoever was heard since joining. */
    Set<UUID> heardPlayers() {
        return new HashSet<>(speakers.values());
    }

    /** How loud {@code player} is talking, see {@link VoicePlayer#level}. */
    float levelOf(UUID player) {
        float most = Level.SILENT;
        for (var s : speakers.entrySet()) if (s.getValue().equals(player)) most = Math.max(most, this.player.level(s.getKey()));
        return most;
    }

    /** How much of {@code player}'s voice reaches the player from where they talk, 0 to 1. */
    float nearness(UUID player) {
        float most = 0;
        for (var s : speakers.entrySet()) if (s.getValue().equals(player)) most = Math.max(most, this.player.nearness(s.getKey()));
        return most;
    }

    /** How far talking carries here, in blocks; 0 while unknown. */
    float range() {
        VoiceMessage.Rules r = rules;
        return r == null ? 0 : r.normal();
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
        if (!offers.allow(System.nanoTime())) return;
        this.game = game;
        this.server = server;
        player.session(offer.session());
        link = new VoiceLink(offer, address, allowed, game, entries -> player.heard(offer.session(), entries));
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
        player.session(0);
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

    /** Whether the player is vanished staff, whom only those who can see them hear nearby, unless {@link #audible}. */
    public boolean vanished() {
        return may(VoiceMessage.VANISHED);
    }

    /** Whether the player is vanished and chose to be heard by everyone nearby. */
    public boolean audible() {
        return may(VoiceMessage.AUDIBLE);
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

    /** Whether the player may be heard over {@code to} now. The link is looked at last: {@link #offered} sets it after the server. */
    private boolean maySend(VoiceLink to) {
        return microphoneOn() && may(VoiceMessage.MAY_TALK) && test.state() == MicTest.State.OFF && to != null && link == to;
    }

    /** Ends the microphone test, whatever it's doing. */
    void stopTest() {
        test.stop();
        player.stopPlayBack();
    }

    private void microphone() {
        MicInput input = null;
        Denoiser denoiser = null;
        boolean sendable = false;
        String name = null;
        short[] frame = new short[VoicePacket.FRAME_SAMPLES];
        VoiceLink[] to = {null}; // the session this talk belongs to
        MicChain chain = new MicChain(mic -> {
            // asked again right before: a mute, a test or another server may have come since. An end has no voice in it
            if (to[0] != null && (mic.opus().length == 0 || maySend(to[0]))) to[0].send(mic);
        });
        long testedAt = System.nanoTime() - AFTER_TEST;
        while (true) {
            try {
                VoiceLink now = link;
                if (now != to[0]) {
                    chain.silence();
                    denoiser = null; // it holds on to the last 10 ms, which were said to the other server
                    to[0] = now;
                }
                boolean wanted = watched || test.state() == MicTest.State.RECORDING || maySend(now);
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
                    denoiser = null; // it learned the noise of the other one
                    noMicrophone = input == null;
                    if (input == null) {
                        quiet(chain);
                        Thread.sleep(2000);
                        continue;
                    }
                }
                // a frame belongs to the test if one ran when it began, and so does what the speakers still play of it
                if (test.state() != MicTest.State.OFF) testedAt = System.nanoTime();
                if (!input.read(frame)) { // unplugged: the default one, or this one when it's back
                    input.close();
                    input = null;
                    quiet(chain);
                    continue;
                }
                // so it does to what was said while muted or in a test: the first frame that is sent starts afresh
                boolean mayBeSent = System.nanoTime() - testedAt > AFTER_TEST && maySend(now);
                if (!settings.suppressNoise || mayBeSent && !sendable) denoiser = null;
                sendable = mayBeSent;
                if (settings.suppressNoise) {
                    if (denoiser == null) denoiser = new Denoiser();
                    denoiser.clean(frame);
                }
                MicChain.amplify(frame, settings.micVolume);
                level = Level.of(frame);
                List<short[]> recorded = test.record(frame);
                if (recorded != null) player.playBack(recorded, test::played);
                if (mayBeSent && maySend(now)) {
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
        public float master() {
            return VoiceClient.master();
        }

        @Override
        public float volume(int speaker) {
            return settings.deafened ? 0 : settings.volume * settings.volumeOf(speakers.get(speaker));
        }

        @Override
        public Speaker open(String device, AudioType type) {
            return Speaker.open(device, type);
        }
    }
}
