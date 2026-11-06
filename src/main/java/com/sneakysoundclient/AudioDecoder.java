package com.sneakysoundclient;

import org.lwjgl.stb.STBVorbis;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.libc.LibCStdlib;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/** Decodes a cached ogg/wav to 48 kHz mono 16-bit PCM. */
public final class AudioDecoder {

    public static final int RATE = 48_000;

    public static short[] decode(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        String name = file.getFileName().toString();
        return name.endsWith(".wav") ? decodeWav(bytes) : decodeOgg(bytes);
    }

    private static short[] decodeOgg(byte[] bytes) throws IOException {
        ByteBuffer mem = MemoryUtil.memAlloc(bytes.length);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            mem.put(bytes).flip();
            IntBuffer channels = stack.mallocInt(1);
            IntBuffer rate = stack.mallocInt(1);
            ShortBuffer pcm = STBVorbis.stb_vorbis_decode_memory(mem, channels, rate);
            if (pcm == null) throw new IOException("stb_vorbis could not decode the file");
            try {
                short[] interleaved = new short[pcm.remaining()];
                pcm.get(interleaved);
                return toMono48k(interleaved, channels.get(0), rate.get(0));
            } finally {
                LibCStdlib.free(pcm);
            }
        } finally {
            MemoryUtil.memFree(mem);
        }
    }

    private static short[] decodeWav(byte[] bytes) throws IOException {
        try (AudioInputStream source = AudioSystem.getAudioInputStream(new ByteArrayInputStream(bytes))) {
            AudioFormat in = source.getFormat();
            AudioFormat pcm16 = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, in.getSampleRate(), 16,
                    in.getChannels(), in.getChannels() * 2, in.getSampleRate(), false);
            try (AudioInputStream converted = AudioSystem.getAudioInputStream(pcm16, source)) {
                byte[] raw = converted.readAllBytes();
                short[] interleaved = new short[raw.length / 2];
                for (int i = 0; i < interleaved.length; i++) {
                    interleaved[i] = (short) ((raw[2 * i] & 0xFF) | (raw[2 * i + 1] << 8));
                }
                return toMono48k(interleaved, in.getChannels(), Math.round(in.getSampleRate()));
            }
        } catch (javax.sound.sampled.UnsupportedAudioFileException e) {
            throw new IOException(e);
        }
    }

    /** Averages channels to mono, then resamples to 48 kHz. */
    static short[] toMono48k(short[] interleaved, int channels, int rate) {
        int frames = interleaved.length / Math.max(1, channels);
        float[] mono = new float[frames];
        for (int f = 0; f < frames; f++) {
            int sum = 0;
            for (int c = 0; c < channels; c++) sum += interleaved[f * channels + c];
            mono[f] = (float) sum / channels;
        }
        if (rate == RATE) return toShorts(mono);
        // TODO: linear interpolation aliases when downsampling; swap for a windowed-sinc resampler.
        int outFrames = (int) ((long) frames * RATE / rate);
        float[] out = new float[outFrames];
        double step = (double) rate / RATE;
        for (int i = 0; i < outFrames; i++) {
            double src = i * step;
            int a = (int) src;
            int b = Math.min(a + 1, frames - 1);
            double t = src - a;
            out[i] = (float) (mono[a] * (1 - t) + mono[b] * t);
        }
        return toShorts(out);
    }

    private static short[] toShorts(float[] in) {
        short[] out = new short[in.length];
        for (int i = 0; i < in.length; i++) {
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(in[i])));
        }
        return out;
    }
}
