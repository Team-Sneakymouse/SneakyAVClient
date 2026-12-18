package com.sneakysoundclient;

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
import static org.lwjgl.openal.EXTFloat32.AL_FORMAT_MONO_FLOAT32;
import static org.lwjgl.openal.SOFTDeviceClock.ALC_DEVICE_CLOCK_SOFT;
import static org.lwjgl.openal.SOFTDeviceClock.alcGetInteger64vSOFT;
import static org.lwjgl.openal.SOFTSourceStartDelay.alSourcePlayAtTimeSOFT;

/**
 * A sound device opened for voices only, as voice chat opens its own: Minecraft's device and context aren't touched, and
 * nobody else can close this one. The engine's thread opens, uses and closes it. The distance model and the listener's
 * gain are voice chat's, so a voice is as loud here as there.
 */
final class AlSpeaker implements Speaker {

    /** Blocks queued ahead: 120 ms, so a slow moment doesn't break the sound. */
    static final int BUFFERS = 6;

    /** One whose context couldn't be cleared from the engine's thread, the only one that touches this. No other is opened until it is. */
    private static AlSpeaker stuck;

    private final long device;
    private final long context;
    private final LongPredicate setContext;
    private final List<Source> sources = new ArrayList<>();

    /**
     * The device called {@code name}, or the system's default for an empty name or one that isn't there, as voice chat
     * does. Throws {@link IllegalStateException} if there's none, it can't do what's needed, or the last one isn't let
     * go of yet.
     */
    static AlSpeaker open(String name) {
        if (!freed()) throw new IllegalStateException("the last sound device can't be let go of");
        long device = name.isEmpty() ? 0 : alcOpenDevice(name);
        if (device == 0) {
            if (!name.isEmpty()) SneakySoundClient.LOGGER.info("No sound device called {}: voices play on the default one", name);
            device = alcOpenDevice((CharSequence) null);
        }
        if (device == 0) throw new IllegalStateException("no sound device");
        return new AlSpeaker(device, null, EXTThreadLocalContext::alcSetThreadContext);
    }

    /** Takes over {@code device}: it's closed with this, or if this can't be made. Tests give the last two. */
    AlSpeaker(long device, IntBuffer attributes, LongPredicate setContext) {
        this.device = device;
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
            alDistanceModel(AL_LINEAR_DISTANCE);
            check("set up");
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
            if (stuck != this) SneakySoundClient.LOGGER.warn("Couldn't let go of the voices' sound context yet");
            stuck = this;
            return;
        }
        if (stuck == this) stuck = null;
        if (context != 0) alcDestroyContext(context);
        if (!alcCloseDevice(device)) SneakySoundClient.LOGGER.warn("Couldn't close the voices' sound device");
        ALC.setCapabilities(null);
    }

    /** Tries again to let go of a speaker that was closed and couldn't be. False if it still can't. */
    static boolean freed() {
        if (stuck != null) stuck.release(true);
        return stuck == null;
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
        alListener3f(AL_POSITION, pose[0], pose[1], pose[2]);
        alListenerfv(AL_ORIENTATION, new float[] {pose[3], pose[4], pose[5], pose[6], pose[7], pose[8]});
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
        }

        @Override
        public void at(double x, double y, double z, float range) {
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
            alBufferData(buffer, AL_FORMAT_MONO_FLOAT32, block, RATE);
            alSourceQueueBuffers(source, buffer);
            check("queue a block");
        }

        @Override
        public void start(long frame) {
            alSourcePlayAtTimeSOFT(source, Speaker.nanos(frame));
            check("start a voice");
        }

        @Override
        public void gain(float gain) {
            alSourcef(source, AL_GAIN, gain);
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
            alDeleteSources(source);
            alDeleteBuffers(buffers);
            free.clear();
        }
    }
}
