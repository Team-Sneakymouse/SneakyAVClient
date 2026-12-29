package com.sneakyav.client.audio;

import org.lwjgl.openal.AL;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.openal.ALCapabilities;
import org.lwjgl.openal.EXTThreadLocalContext;

import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;

import static org.lwjgl.openal.AL11.*;
import static org.lwjgl.openal.ALC11.alcCloseDevice;
import static org.lwjgl.openal.ALC11.alcCreateContext;
import static org.lwjgl.openal.ALC11.alcDestroyContext;
import static org.lwjgl.openal.ALC11.alcGetInteger;
import static org.lwjgl.openal.ALC11.alcOpenDevice;
import static org.lwjgl.openal.EXTDisconnect.ALC_CONNECTED;
import static org.lwjgl.openal.EXTEfx.*;
import static org.lwjgl.openal.EXTFloat32.AL_FORMAT_MONO_FLOAT32;
import static org.lwjgl.openal.EXTFloat32.AL_FORMAT_STEREO_FLOAT32;
import static org.lwjgl.openal.SOFTDeviceClock.ALC_DEVICE_CLOCK_SOFT;
import static org.lwjgl.openal.SOFTDeviceClock.alcGetInteger64vSOFT;
import static org.lwjgl.openal.SOFTSourceStartDelay.alSourcePlayAtTimeSOFT;

/**
 * A sound device opened for voices only, as voice chat opens its own: Minecraft's device and context aren't touched, and
 * nobody else can close this one. The engine's thread opens, uses and closes it. The distance model, the listener's gain
 * and how a place is heard ({@link AudioType}) are voice chat's, so a voice is as loud here as there.
 */
final class AlSpeaker implements Speaker {

    /** Blocks queued ahead: 120 ms, so a slow moment doesn't break the sound. */
    static final int BUFFERS = 6;

    /** This thread's one whose context couldn't be cleared from it. No other is opened on it until it is. */
    private static final ThreadLocal<AlSpeaker> STUCK = new ThreadLocal<>();

    private final long device;
    private final long context;
    private final LongPredicate setContext;
    private final AudioType type;
    /** As last given: position, forward and up. */
    private float[] pose = {0, 0, 0, 0, 0, -1, 0, 1, 0};
    private final List<Source> sources = new ArrayList<>();
    /** Whether the device can echo; and the room's effect, where it goes in, and the filter that says how much, once one was needed. */
    private boolean echoes;
    private int reverb, slot, send;
    private Room room = Room.NONE;

    /**
     * The device called {@code name}, or the system's default for an empty name or one that isn't there, as voice chat
     * does. Throws {@link IllegalStateException} if there's none, it can't do what's needed, or the last one isn't let
     * go of yet.
     */
    static AlSpeaker open(String name, AudioType type) {
        if (!freed()) throw new IllegalStateException("the last sound device can't be let go of");
        long device = name.isEmpty() ? 0 : alcOpenDevice(name);
        if (device == 0) {
            if (!name.isEmpty()) AudioModule.LOGGER.info("No sound device called {}: voices play on the default one", name);
            device = alcOpenDevice((CharSequence) null);
        }
        if (device == 0) throw new IllegalStateException("no sound device");
        return new AlSpeaker(device, type, null, EXTThreadLocalContext::alcSetThreadContext);
    }

    /** Takes over {@code device}: it's closed with this, or if this can't be made. Tests give the last two. */
    AlSpeaker(long device, AudioType type, IntBuffer attributes, LongPredicate setContext) {
        this.device = device;
        this.type = type;
        this.setContext = setContext;
        long made = 0;
        boolean current = false;
        boolean ok = false;
        try {
            ALCCapabilities caps = ALC.createCapabilities(device);
            if (!caps.ALC_EXT_thread_local_context) throw new IllegalStateException("no thread contexts in this OpenAL");
            if (!caps.ALC_SOFT_device_clock) throw new IllegalStateException("no device clock in this OpenAL");
            if (!caps.ALC_EXT_disconnect) throw new IllegalStateException("no word of unplugged devices in this OpenAL");
            made = alcCreateContext(device, attributes);
            if (made == 0) throw new IllegalStateException("no OpenAL context");
            // without it, every call below would reach Minecraft's own context
            current = setContext.test(made);
            if (!current) throw new IllegalStateException("this thread can't have an OpenAL context of its own");
            ALCapabilities al = AL.createCapabilities(caps);
            AL.setCurrentThread(al);
            if (!al.AL_SOFT_source_start_delay) throw new IllegalStateException("no scheduled starts in this OpenAL");
            if (!al.AL_EXT_FLOAT32) throw new IllegalStateException("no float samples in this OpenAL");
            alDistanceModel(type == AudioType.NORMAL ? AL_LINEAR_DISTANCE : AL_NONE);
            check("set up");
            echoes = caps.ALC_EXT_EFX && alcGetInteger(device, ALC_MAX_AUXILIARY_SENDS) > 0;
            ok = true;
        } finally {
            context = made;
            if (!ok) release(current);
        }
    }

    private void release(boolean current) {
        AL.setCurrentThread(null);
        if (current && !setContext.test(0)) {
            // it's still this thread's: kept, rather than pulled out from under it, until that works
            if (STUCK.get() != this) AudioModule.LOGGER.warn("Couldn't let go of the voices' sound context yet");
            STUCK.set(this);
            return;
        }
        if (STUCK.get() == this) STUCK.remove();
        if (context != 0) alcDestroyContext(context);
        if (!alcCloseDevice(device)) AudioModule.LOGGER.warn("Couldn't close the voices' sound device");
        ALC.setCapabilities(null);
    }

    /** Tries again to let go of a speaker that was closed and couldn't be. False if it still can't. */
    static boolean freed() {
        if (STUCK.get() != null) STUCK.get().release(true);
        return STUCK.get() == null;
    }

    private static void check(String what) {
        int error = alGetError();
        if (error != AL_NO_ERROR) throw new IllegalStateException("OpenAL error " + error + ": " + what);
    }

    @Override
    public long nanos() {
        return alcGetInteger64vSOFT(device, ALC_DEVICE_CLOCK_SOFT);
    }

    @Override
    public boolean connected() {
        return alcGetInteger(device, ALC_CONNECTED) != 0;
    }

    @Override
    public void listener(float[] pose) {
        this.pose = pose;
        alListener3f(AL_POSITION, pose[0], pose[1], pose[2]);
        alListenerfv(AL_ORIENTATION, new float[] {pose[3], pose[4], pose[5], pose[6], pose[7], pose[8]});
    }

    @Override
    public void room(Room room) {
        boolean same = Math.abs(room.seconds() - this.room.seconds()) < 0.05 && Math.abs(room.level() - this.room.level()) < 0.01;
        if (!echoes || same && (room.level() > 0 || this.room.level() == 0)) return;
        if (slot == 0 && !makeSlot()) return;
        this.room = room;
        if (room.level() > 0) { // with none left, what still rings may end as it was
            alEffectf(reverb, AL_REVERB_DECAY_TIME, Math.clamp(room.seconds(), AL_REVERB_MIN_DECAY_TIME, AL_REVERB_MAX_DECAY_TIME));
            alAuxiliaryEffectSloti(slot, AL_EFFECTSLOT_EFFECT, reverb);
        }
        alAuxiliaryEffectSlotf(slot, AL_EFFECTSLOT_GAIN, room.level());
        check("set the room");
    }

    private boolean makeSlot() {
        alGetError();
        reverb = alGenEffects();
        alEffecti(reverb, AL_EFFECT_TYPE, AL_EFFECT_REVERB);
        alEffectf(reverb, AL_REVERB_GAIN, 1f); // the slot's gain is the level
        slot = alGenAuxiliaryEffectSlots();
        send = alGenFilters();
        alFilteri(send, AL_FILTER_TYPE, AL_FILTER_LOWPASS);
        if (alGetError() == AL_NO_ERROR) return true;
        AudioModule.LOGGER.info("This sound device has no room echo");
        letGoOfRoom();
        echoes = false;
        return false;
    }

    private void letGoOfRoom() {
        if (slot != 0) alDeleteAuxiliaryEffectSlots(slot);
        if (reverb != 0) alDeleteEffects(reverb);
        if (send != 0) alDeleteFilters(send);
        slot = reverb = send = 0;
        alGetError();
    }

    @Override
    public Voice open() {
        alGetError();
        int source = alGenSources();
        if (alGetError() != AL_NO_ERROR) return null;
        Source voice = new Source(source);
        if (alGetError() != AL_NO_ERROR) {
            voice.close();
            return null;
        }
        sources.add(voice);
        return voice;
    }

    @Override
    public void close() {
        try {
            for (Source source : List.copyOf(sources)) source.close();
            letGoOfRoom();
        } finally {
            release(true);
        }
    }

    private final class Source implements Voice {
        private final int source;
        private final int[] buffers = new int[BUFFERS];
        private final ArrayDeque<Integer> free = new ArrayDeque<>();
        /** A block of it was played to the end. */
        private boolean played;
        private float gain = 1f, echo;
        /** Unless {@link AudioType#NORMAL}: what distance leaves of it, and how much of it goes left and right. */
        private float near = 1f;
        private float[] sides = AudioType.even(1, 1);

        Source(int source) {
            this.source = source;
            alGenBuffers(buffers);
            for (int buffer : buffers) free.add(buffer);
            alSourcef(source, AL_REFERENCE_DISTANCE, 0f);
            flat();
        }

        @Override
        public void flat() {
            alSourcei(source, AL_SOURCE_RELATIVE, AL_TRUE);
            alSource3f(source, AL_POSITION, 0f, 0f, 0f);
            // as linear distance from nothing to nothing isn't a number
            alSourcef(source, AL_MAX_DISTANCE, 1f);
            near = 1f;
            sides = AudioType.even(1, 1);
            alSourcef(source, AL_GAIN, gain);
        }

        @Override
        public void at(double x, double y, double z, float range) {
            if (type != AudioType.NORMAL) { // OpenAL has it on the listener's head, and all of this goes into the sound
                double dx = x - pose[0], dy = y - pose[1], dz = z - pose[2];
                near = (float) Math.max(0, 1 - Math.sqrt(dx * dx + dy * dy + dz * dz) / range);
                if (type == AudioType.REDUCED) sides = AudioType.sides(pose, x, y, z);
                alSourcef(source, AL_GAIN, gain * near);
                return;
            }
            alSourcei(source, AL_SOURCE_RELATIVE, AL_FALSE);
            alSource3f(source, AL_POSITION, (float) x, (float) y, (float) z);
            alSourcef(source, AL_MAX_DISTANCE, range);
        }

        @Override
        public int room() {
            for (int done = alGetSourcei(source, AL_BUFFERS_PROCESSED); done > 0; done--) {
                free.add(alSourceUnqueueBuffers(source));
                played = true;
            }
            return free.size();
        }

        @Override
        public void queue(float[] block) {
            int buffer = free.remove();
            if (type == AudioType.REDUCED) alBufferData(buffer, AL_FORMAT_STEREO_FLOAT32, stereo(block), RATE);
            else alBufferData(buffer, AL_FORMAT_MONO_FLOAT32, block, RATE);
            alSourceQueueBuffers(source, buffer);
            check("queue a block");
        }

        private float[] stereo(float[] block) {
            float[] both = new float[block.length * 2];
            for (int i = 0; i < block.length; i++) {
                both[2 * i] = block[i] * sides[0];
                both[2 * i + 1] = block[i] * sides[1];
            }
            return both;
        }

        @Override
        public void start(long frame) {
            alSourcePlayAtTimeSOFT(source, Speaker.nanos(frame));
            check("start a voice");
        }

        @Override
        public void gain(float gain) {
            this.gain = gain;
            alSourcef(source, AL_GAIN, gain * near);
        }

        @Override
        public void echo(float part) {
            if (slot == 0 || Math.abs(part - echo) < 0.005 && (part > 0 || echo == 0)) return;
            echo = part;
            if (part > 0) {
                alFilterf(send, AL_LOWPASS_GAIN, Math.min(part, 1));
                // the part given is all there is to it: OpenAL would add its own idea of distance
                alSourcei(source, AL_AUXILIARY_SEND_FILTER_GAIN_AUTO, AL_FALSE);
                alSource3i(source, AL_AUXILIARY_SEND_FILTER, slot, 0, send);
            } else alSource3i(source, AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
            check("send to the room");
        }

        @Override
        public boolean started() {
            return played || alGetSourcei(source, AL_BUFFERS_PROCESSED) > 0 || alGetSourcei(source, AL_SAMPLE_OFFSET) > 0;
        }

        @Override
        public boolean dry() {
            return alGetSourcei(source, AL_SOURCE_STATE) == AL_STOPPED;
        }

        @Override
        public void close() {
            if (!sources.remove(this) && free.size() == 0) return;
            alSourceStop(source);
            alSourcei(source, AL_BUFFER, 0);
            if (echo > 0) alSource3i(source, AL_AUXILIARY_SEND_FILTER, AL_EFFECTSLOT_NULL, 0, AL_FILTER_NULL);
            alDeleteSources(source);
            alDeleteBuffers(buffers);
            free.clear();
        }
    }
}
