package com.sneakyav.client.voice;

import com.sneakyav.client.api.VoiceAddon;
import com.sneakyav.client.api.VoiceAddons;
import com.sneakyav.client.audio.AudioType;
import com.sneakyav.client.audio.AudioModule;
import com.sneakyav.client.audio.Ears;
import com.sneakyav.client.audio.Karaoke;
import com.sneakyav.client.audio.Speaker;
import com.sneakyav.client.audio.VoiceOutput;
import com.sneakyav.client.audio.voice.PlayerVolumes;
import com.sneakyav.client.audio.voice.SoundVolumes;
import com.sneakyav.protocol.VoiceMessage;
import com.sneakyav.protocol.VoicePacket;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.GeneralSecurityException;
import java.util.HashMap;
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
    private final SoundSurroundings surroundings = new SoundSurroundings();
    private final VoicePlayers players = new VoicePlayers(this);
    private final ServerSounds sounds = new ServerSounds(this);

    /** Whose number in the bundles it is: a player's, or a sound's on {@code slider}, perhaps put on an entity. */
    private record Source(UUID player, String slider, int entity, boolean own) { }

    private final Map<Integer, Source> sources = new ConcurrentHashMap<>();
    /** Where the entities are that sounds were put on, as of the last tick. */
    private volatile Map<Integer, double[]> places = Map.of();
    private volatile VoiceLink link;
    private volatile VoiceMessage.Rules rules;
    private Consumer<VoiceMessage> game;
    private volatile String server = "";
    /** Each offer costs a thread and maybe a name lookup: a few at once are normal, many are a server gone wrong. */
    private final Pace offers = new Pace(5, 5_000_000_000L);
    /** Nothing is sent for this long after a microphone test, while its last sound fades from the speakers. */
    private static final long AFTER_TEST = 300_000_000L;

    /** Minecraft's Master Volume, 0 to 1, as of the last tick. Voices follow it, but none of its other sliders. */
    volatile float master = 1;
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
        VoiceOutput.own(() -> connected() ? new Output() : null);
        Thread.ofPlatform().daemon().name("SneakyAV microphone").start(this::microphone);
    }

    /** Whether this server has our voice chat and we are on it. */
    public boolean connected() {
        return link != null;
    }

    /** The other players and their volumes, for the audio menu. */
    public PlayerVolumes players() {
        return players;
    }

    /** Whoever was heard since joining. */
    Set<UUID> heardPlayers() {
        Set<UUID> heard = new HashSet<>();
        for (Source s : sources.values()) if (s.player() != null) heard.add(s.player());
        return heard;
    }

    /** How loud {@code player} is talking, see {@link VoicePlayer#level}. */
    float levelOf(UUID player) {
        float most = Level.SILENT;
        for (var s : sources.entrySet()) if (player.equals(s.getValue().player())) most = Math.max(most, this.player.level(s.getKey()));
        return most;
    }

    /** The server's sounds and their volumes, for the audio menu. */
    public SoundVolumes sounds() {
        return sounds;
    }

    /** How loud the sounds on {@code slider} arrive at the player, before their volumes. */
    float levelOfSound(String slider) {
        float most = player.localLevel(slider);
        for (var s : sources.entrySet()) {
            if (!slider.equals(s.getValue().slider())) continue;
            float db = player.level(s.getKey());
            if (db > Level.SILENT) most = Math.max(most, db + Level.db(player.nearness(s.getKey())));
        }
        return most;
    }

    /** Every client tick: where the entities are now that sounds come from, and what is between them and the player. */
    public void tick(Minecraft minecraft) {
        surroundings.tick(minecraft, settings.acoustics, player.placed(), id -> {
            Source s = sources.get(id);
            return s != null && s.slider() != null;
        });
        if (sources.isEmpty() || minecraft.level == null) return;
        Map<Integer, double[]> now = new HashMap<>();
        for (Source s : sources.values()) {
            if (s.slider() == null || s.entity() < 0 || now.containsKey(s.entity())) continue;
            Entity entity = minecraft.level.getEntity(s.entity());
            if (entity != null) now.put(s.entity(), new double[]{entity.getX(), entity.getEyeY(), entity.getZ()});
        }
        places = now;
    }

    /** How much of {@code player}'s voice reaches the player from where they talk, 0 to 1. */
    float nearness(UUID player) {
        float most = 0;
        for (var s : sources.entrySet()) if (player.equals(s.getValue().player())) most = Math.max(most, this.player.nearness(s.getKey()));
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
            case VoiceMessage.Speaker s -> sources.put(s.id(), new Source(s.player(), null, -1, s.own()));
            case VoiceMessage.Sound s -> sources.put(s.id(), new Source(null, s.slider(), s.entity(), false));
            case VoiceMessage.Sliders s -> sounds.sliders(s.sliders());
            case VoiceMessage.Frame f -> {
                VoiceLink l = link;
                if (l != null) l.receive(f.packet(), f.packet().length);
            }
            default -> { }
        }
    }

    public void disconnected() {
        surroundings.clear();
        VoiceLink l = link;
        link = null;
        rules = null;
        sources.clear();
        places = Map.of();
        sounds.sliders(List.of());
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

    /** Whether the player sings karaoke for {@code to}: their voice goes there with the music, while the server mutes them here. */
    private boolean maySing(VoiceLink to) {
        return Karaoke.singing() && microphoneOn() && test.state() == MicTest.State.OFF && to != null && link == to;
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
        MicChain.Gate sings = new MicChain.Gate();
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
                boolean singing = maySing(now);
                boolean wanted = watched || test.state() == MicTest.State.RECORDING || singing || maySend(now);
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
                boolean afterTest = System.nanoTime() - testedAt > AFTER_TEST;
                boolean mayBeSent = afterTest && maySend(now);
                if (!settings.suppressNoise || mayBeSent && !sendable) denoiser = null;
                sendable = mayBeSent;
                // before the noise is taken out, which would take some of the singing with it
                short[] sung = singing && afterTest ? frame.clone() : null;
                if (settings.suppressNoise) {
                    if (denoiser == null) denoiser = new Denoiser();
                    denoiser.clean(frame);
                }
                MicChain.amplify(frame, settings.micVolume);
                level = Level.of(frame);
                List<short[]> recorded = test.record(frame);
                if (recorded != null) player.playBack(recorded, test::played);
                boolean special = whisperKey || shoutKey;
                Boolean key = settings.pushToTalk ? talkKey || special : null;
                // a song changes nothing about when the microphone is heard: the player's key, or their voice
                boolean sang = false;
                if (sung == null) sings.close();
                else if (sings.open(frame, key, settings.threshold) && maySing(now)) {
                    MicChain.amplify(sung, settings.micVolume);
                    Karaoke.onMicFrame(sung);
                    sang = true;
                }
                if (mayBeSent && maySend(now)) {
                    int mode = whisperKey ? VoicePacket.WHISPER : shoutKey && may(VoiceMessage.MAY_SHOUT) ? VoicePacket.SHOUT : VoicePacket.NORMAL;
                    // an add-on's key talks here, but doesn't sing
                    Boolean talks = VoiceAddons.now().talks() ? Boolean.TRUE : key;
                    chain.frame(frame, talks, special || settings.pushToTalk && talkKey, settings.pushToTalk ? 0 : MicChain.HANG_FRAMES, settings.threshold, mode);
                } else chain.silence();
                talking = sang || chain.talking();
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
            return master;
        }

        @Override
        public float volume(int speaker) {
            Source s = sources.get(speaker);
            if (s == null) return UNKNOWN;
            if (s.slider() != null) return volume(s.slider());
            return settings.deafened ? 0 : settings.volume * settings.volumeOf(s.player());
        }

        @Override
        public boolean sound(int speaker) {
            Source s = sources.get(speaker);
            return s != null && s.slider() != null;
        }

        @Override
        public float volume(String slider) {
            return settings.soundVolume(slider);
        }

        @Override
        public double[] entity(int speaker) {
            Source s = sources.get(speaker);
            return s == null ? null : places.get(s.entity());
        }

        @Override
        public void heard(int speaker) {
            Source s = sources.get(speaker);
            if (s != null && s.slider() != null) AudioModule.heard(s.slider());
        }

        @Override
        public boolean ownVoice(int speaker, short[] pcm, VoiceAddon.Place from) {
            Source s = sources.get(speaker);
            return s != null && s.own() && VoiceAddons.now().ownVoice(s.player(), pcm, from);
        }

        @Override
        public float walls(int speaker) {
            return surroundings.walls(speaker);
        }

        @Override
        public Speaker.Room room() {
            return surroundings.room();
        }

        @Override
        public Speaker open(String device, AudioType type) {
            return Speaker.open(device, type);
        }
    }

    /** Our voice chat as what the mod plays the server's songs and karaoke on. */
    private final class Output implements VoiceOutput {
        /** SneakySendSound's own slider, which the server adds. */
        private static final String SLIDER = "sendsound";
        /** Simple Voice Chat's usual delay, which servers count on, and ours: the frames a sound waits for before its first is played, and half a round. */
        private static final long USUAL_NANOS = 100_000_000L, OURS_NANOS = (JitterBuffer.SOUND - 1) * 20_000_000L + 10_000_000L;

        @Override
        public Consumer<short[]> channel(int slot) {
            return frame -> {
                AudioModule.heard(SLIDER);
                player.local(slot, SLIDER, frame);
            };
        }

        @Override
        public String notReady() {
            return connected() ? null : "voice chat is not connected";
        }

        @Override
        public float volume(String slider) {
            return connected() ? master * settings.soundVolume(slider) : 0;
        }

        @Override
        public long laterThanUsualNanos() {
            return OURS_NANOS - USUAL_NANOS;
        }
    }
}
