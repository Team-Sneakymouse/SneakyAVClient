package com.sneakysoundclient;

import org.lwjgl.openal.AL;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.openal.ALCapabilities;

import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.openal.AL11.*;
import static org.lwjgl.openal.ALC11.alcCreateContext;
import static org.lwjgl.openal.ALC11.alcDestroyContext;
import static org.lwjgl.openal.EXTFloat32.AL_FORMAT_MONO_FLOAT32;
import static org.lwjgl.openal.EXTThreadLocalContext.alcSetThreadContext;
import static org.lwjgl.openal.SOFTDeviceClock.ALC_DEVICE_CLOCK_SOFT;
import static org.lwjgl.openal.SOFTDeviceClock.alcGetInteger64vSOFT;
import static org.lwjgl.openal.SOFTSourceStartDelay.alSourcePlayAtTimeSOFT;

/**
 * A context of our own on the sound device Minecraft has open, so voices come out where the game's sound does, set only
 * on the engine's thread: Minecraft's own context isn't touched. It must be closed before Minecraft closes the device.
 * The distance model and the listener's gain are voice chat's, so a voice is as loud here as there.
 */
final class AlSpeaker implements Speaker {

    /** Blocks queued ahead: 120 ms, so a slow moment doesn't break the sound. */
    static final int BUFFERS = 6;

    private final long device;
    private final long context;
    private final List<Source> sources = new ArrayList<>();

    /** On the thread that will use it. Throws {@link IllegalStateException} if this device can't do what's needed. */
    AlSpeaker(long device) {
        this(device, null);
    }

    /** With context attributes, for a loopback device in tests. */
    AlSpeaker(long device, IntBuffer attributes) {
        this.device = device;
        ALCCapabilities caps = ALC.createCapabilities(device);
        if (!caps.ALC_EXT_thread_local_context) throw new IllegalStateException("no thread contexts in this OpenAL");
        if (!caps.ALC_SOFT_device_clock) throw new IllegalStateException("no device clock in this OpenAL");
        context = alcCreateContext(device, attributes);
        if (context == 0) throw new IllegalStateException("no OpenAL context");
        boolean ok = false;
        try {
            alcSetThreadContext(context);
            ALCapabilities al = AL.createCapabilities(caps);
            AL.setCurrentThread(al);
            if (!al.AL_SOFT_source_start_delay) throw new IllegalStateException("no scheduled starts in this OpenAL");
            if (!al.AL_EXT_FLOAT32) throw new IllegalStateException("no float samples in this OpenAL");
            alDistanceModel(AL_LINEAR_DISTANCE);
            alGetError();
            ok = true;
        } finally {
            if (!ok) release();
        }
    }

    private void release() {
        alcSetThreadContext(0);
        AL.setCurrentThread(null);
        alcDestroyContext(context);
    }

    @Override
    public long nanos() {
        return alcGetInteger64vSOFT(device, ALC_DEVICE_CLOCK_SOFT);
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
            release();
        }
    }

    private final class Source implements Voice {
        private final int source;
        private final int[] buffers = new int[BUFFERS];
        private final ArrayDeque<Integer> free = new ArrayDeque<>();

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
            for (int done = alGetSourcei(source, AL_BUFFERS_PROCESSED); done > 0; done--) free.add(alSourceUnqueueBuffers(source));
            return free.size();
        }

        @Override
        public void queue(float[] block) {
            int buffer = free.remove();
            alBufferData(buffer, AL_FORMAT_MONO_FLOAT32, block, RATE);
            alSourceQueueBuffers(source, buffer);
        }

        @Override
        public void start(long frame) {
            alSourcePlayAtTimeSOFT(source, Speaker.nanos(frame));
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
