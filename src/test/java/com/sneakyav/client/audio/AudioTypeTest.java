package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.EXTThreadLocalContext;
import org.lwjgl.openal.SOFTHRTF;
import org.lwjgl.openal.SOFTLoopback;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.lwjgl.openal.AL11.*;

/** A voice is as loud in each ear as voice chat 2.6.28 would play it, whatever its "3D audio type". */
@Timeout(60)
class AudioTypeTest {

    private static final int RATE = 48_000;
    private static final float TONE = 0.1f, RANGE = 32f;
    /** Looking south (+z) from 70 up, a little off the origin. */
    private static final float[] POSE = {5, 70, -3, 0, 0, 1, 0, 1, 0};

    /** Where it is from the listener: to the south is ahead, to the west (-x) is right. */
    @ParameterizedTest
    @CsvSource({"flat,0,0,0", "ahead,0,0,8", "behind,0,0,-8", "right,-8,0,0", "left,8,0,0", "rightBehind,-5,0,-9", "leftAbove,6,12,3", "far,-20,3,20"})
    void isAsLoudAsVoiceChat(String name, float x, float y, float z) {
        float[] place = name.equals("flat") ? null : new float[] {POSE[0] + x, POSE[1] + y, POSE[2] + z};
        for (AudioType type : AudioType.values()) {
            for (boolean headphones : new boolean[] {false, true}) {
                for (float volume : new float[] {0.5f, 3f}) {
                    double[] theirs = voiceChat(type, headphones, volume, place);
                    double[] ours = mod(type, headphones, volume, place);
                    for (int ear = 0; ear < 2; ear++) {
                        assertEquals(theirs[ear], ours[ear], theirs[ear] * 0.005 + 1e-5,
                                type + " ear " + ear + (headphones ? " headphones" : "") + " at " + volume);
                    }
                }
            }
        }
    }

    @Test
    void facingIsFoundLookingStraightUpOrDownToo() {
        float[] level = AudioType.sides(POSE, -3, 70, -3);
        assertArrayEquals(level, AudioType.sides(new float[] {5, 70, -3, 0, 1, 0, 0, 0, -1}, -3, 70, -3), 1e-5f);
        assertArrayEquals(level, AudioType.sides(new float[] {5, 70, -3, 0, -1, 0, 0, 0, 1}, -3, 70, -3), 1e-5f);
    }

    @Test
    void anUnknownSettingIsVoiceChatsDefault() {
        assertEquals(AudioType.REDUCED, AudioType.of("REDUCED"));
        assertEquals(AudioType.NORMAL, AudioType.of(""));
        assertEquals(AudioType.NORMAL, AudioType.of(null));
    }

    private static float tone(int i) {
        return Math.round(32768 * TONE * Math.sin(2 * Math.PI * 440 * i / RATE)) / 32768f;
    }

    private static double[] mod(AudioType type, boolean headphones, float volume, float[] place) {
        long device = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
        try (AlSpeaker speaker = new AlSpeaker(device, type, stereo(headphones), EXTThreadLocalContext::alcSetThreadContext)) {
            speaker.listener(POSE);
            Speaker.Voice voice = speaker.open();
            if (place == null) voice.flat();
            else voice.at(place[0], place[1], place[2], RANGE);
            for (int block = 0; block < AlSpeaker.BUFFERS; block++) {
                float[] samples = new float[VoiceTrack.BLOCK];
                for (int i = 0; i < samples.length; i++) samples[i] = tone(block * samples.length + i) * volume;
                voice.queue(samples);
            }
            voice.start(0);
            return render(device);
        }
    }

    /** The calls ALSpeaker, FakeALSpeaker (reduced) and MonoALSpeaker (off) make. */
    private static double[] voiceChat(AudioType type, boolean headphones, float volume, float[] place) {
        long device = SOFTLoopback.alcLoopbackOpenDeviceSOFT((ByteBuffer) null);
        long context = ALC10.alcCreateContext(device, stereo(headphones));
        EXTThreadLocalContext.alcSetThreadContext(context);
        AL.setCurrentThread(AL.createCapabilities(ALC.createCapabilities(device)));
        try {
            int source = alGenSources();
            short[] mono = new short[AlSpeaker.BUFFERS * VoiceTrack.BLOCK];
            for (int i = 0; i < mono.length; i++) mono[i] = (short) (tone(i) * 32768);
            alSourcef(source, AL_REFERENCE_DISTANCE, 0f);
            alSourcef(source, AL_MAX_GAIN, 16f);
            int buffer = alGenBuffers();
            float gain = volume;
            if (type == AudioType.NORMAL) {
                alDistanceModel(AL_LINEAR_DISTANCE);
                alListener3f(AL_POSITION, POSE[0], POSE[1], POSE[2]);
                alListenerfv(AL_ORIENTATION, new float[] {POSE[3], POSE[4], POSE[5], POSE[6], POSE[7], POSE[8]});
                alSourcef(source, AL_MAX_DISTANCE, place == null ? 48f : RANGE);
                alSourcei(source, AL_SOURCE_RELATIVE, place == null ? AL_TRUE : AL_FALSE);
                if (place != null) alSource3f(source, AL_POSITION, place[0], place[1], place[2]);
            } else {
                alDistanceModel(AL_NONE);
                if (place != null) gain *= 1 - Math.hypot(Math.hypot(place[0] - POSE[0], place[1] - POSE[1]), place[2] - POSE[2]) / RANGE;
            }
            if (type == AudioType.REDUCED) alBufferData(buffer, AL_FORMAT_STEREO16, reduced(mono, place), RATE);
            else alBufferData(buffer, AL_FORMAT_MONO16, mono, RATE);
            alSourcef(source, AL_GAIN, gain);
            alSourceQueueBuffers(source, buffer);
            alSourcePlay(source);
            assertEquals(AL_NO_ERROR, alGetError());
            return render(device);
        } finally {
            AL.setCurrentThread(null);
            EXTThreadLocalContext.alcSetThreadContext(0);
            ALC10.alcDestroyContext(context);
            ALC10.alcCloseDevice(device);
            ALC.setCapabilities(null);
        }
    }

    /** PositionalAudioUtils.convertToStereo, for a listener whose yaw is 0. */
    private static short[] reduced(short[] mono, float[] place) {
        float left = 1, right = 1;
        if (place != null) {
            float rot = (float) Math.toDegrees(Math.atan2(-(place[0] - POSE[0]), place[2] - POSE[2])) / 180f;
            float perc = rot < -0.5f ? -(0.5f + (rot + 0.5f)) : rot > 0.5f ? 0.5f - (rot - 0.5f) : rot;
            perc *= 1 - Math.min(Math.abs(POSE[1] - place[1]) / 32f, 1f);
            left = perc < 0 ? Math.abs(perc * 1.4f) + 0.3f : 0.3f;
            right = perc >= 0 ? perc * 1.4f + 0.3f : 0.3f;
            float fill = 1 - Math.max(left, right);
            left += fill;
            right += fill;
        }
        float power = (float) Math.sqrt(left * left + right * right);
        short[] both = new short[mono.length * 2];
        for (int i = 0; i < mono.length; i++) {
            both[2 * i] = (short) (mono[i] * (left / power));
            both[2 * i + 1] = (short) (mono[i] * (right / power));
        }
        return both;
    }

    private static IntBuffer stereo(boolean headphones) {
        return BufferUtils.createIntBuffer(16).put(new int[] {
                SOFTLoopback.ALC_FORMAT_CHANNELS_SOFT, SOFTLoopback.ALC_STEREO_SOFT, SOFTLoopback.ALC_FORMAT_TYPE_SOFT, SOFTLoopback.ALC_FLOAT_SOFT,
                ALC10.ALC_FREQUENCY, RATE, SOFTHRTF.ALC_HRTF_SOFT, headphones ? ALC10.ALC_TRUE : ALC10.ALC_FALSE, 0}).flip();
    }

    /** How loud each ear is, over whole periods once it's going. */
    private static double[] render(long device) {
        int skip = 1200, length = 4 * 1200;
        FloatBuffer out = BufferUtils.createFloatBuffer(2 * (skip + length));
        SOFTLoopback.alcRenderSamplesSOFT(device, out, skip + length);
        double[] sum = new double[2];
        for (int i = 2 * skip; i < out.capacity(); i++) sum[i % 2] += out.get(i) * out.get(i);
        return new double[] {Math.sqrt(sum[0] / length), Math.sqrt(sum[1] / length)};
    }
}
