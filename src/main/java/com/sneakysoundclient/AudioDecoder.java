package com.sneakysoundclient;

import com.jcraft.jogg.Packet;
import com.jcraft.jogg.Page;
import com.jcraft.jogg.StreamState;
import com.jcraft.jogg.SyncState;
import com.jcraft.jorbis.Block;
import com.jcraft.jorbis.Comment;
import com.jcraft.jorbis.DspState;
import com.jcraft.jorbis.Info;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Decodes a cached ogg/wav to 48 kHz mono 16-bit PCM. Files over {@link #MAX_SECONDS} long, or with a sample rate or
 * channel count outside what real audio uses, are turned down before they can take much memory.
 */
public final class AudioDecoder {

    public static final int RATE = 48_000;
    /** The server's own default limit (audio.max-seconds). */
    static final int MAX_SECONDS = 600;
    static final int MIN_RATE = 8_000;
    static final int MAX_RATE = 192_000;
    static final int MAX_CHANNELS = 8;

    public static short[] decode(Path file) throws IOException {
        return decode(file, MAX_SECONDS);
    }

    static short[] decode(Path file, int maxSeconds) throws IOException {
        if (Files.size(file) > FileCache.MAX_FILE_BYTES) throw new IOException("too big");
        byte[] bytes = Files.readAllBytes(file);
        String name = file.getFileName().toString();
        return name.toLowerCase(java.util.Locale.ROOT).endsWith(".wav") ? decodeWav(bytes, maxSeconds) : decodeOgg(bytes, maxSeconds);
    }

    private static void check(int channels, float rate) throws IOException {
        if (channels < 1 || channels > MAX_CHANNELS) throw new IOException(channels + " channels");
        if (!(rate >= MIN_RATE && rate <= MAX_RATE)) throw new IOException("sample rate " + rate);
    }

    /**
     * Ogg Vorbis through JOrbis, the same pure-Java decoder the server uses. Not stb_vorbis: Minecraft's LWJGL allocates
     * its output on a different heap than LibCStdlib.free releases, which corrupted the native heap and crashed the game.
     */
    private static short[] decodeOgg(byte[] bytes, int maxSeconds) throws IOException {
        SyncState sync = new SyncState();
        sync.init();
        StreamState stream = new StreamState();
        Page page = new Page();
        Packet packet = new Packet();
        Info info = new Info();
        info.init();
        Comment comment = new Comment();
        comment.init();
        DspState dsp = new DspState();
        Block block = new Block(dsp);
        int[] read = {0};
        java.util.function.BooleanSupplier more = () -> {
            if (read[0] >= bytes.length) return false;
            int n = Math.min(4096, bytes.length - read[0]);
            int at = sync.buffer(n);
            System.arraycopy(bytes, read[0], sync.data, at, n);
            sync.wrote(n);
            read[0] += n;
            return true;
        };
        try {
            if (!more.getAsBoolean() || sync.pageout(page) != 1) throw new IOException("not an Ogg file");
            stream.init(page.serialno());
            if (stream.pagein(page) < 0 || stream.packetout(packet) != 1) throw new IOException("broken Ogg header");
            if (info.synthesis_headerin(comment, packet) < 0) throw new IOException("not an Ogg Vorbis file");
            int headers = 1;
            while (headers < 3) {
                int result = sync.pageout(page);
                if (result == 0) {
                    if (!more.getAsBoolean()) throw new IOException("Ogg file ends inside its headers");
                } else if (result == 1) {
                    stream.pagein(page);
                    while (headers < 3) {
                        int r = stream.packetout(packet);
                        if (r == 0) break;
                        if (r < 0 || info.synthesis_headerin(comment, packet) < 0) throw new IOException("broken Vorbis header");
                        headers++;
                    }
                }
            }
            int channels = info.channels;
            check(channels, info.rate);
            long maxSamples = (long) maxSeconds * info.rate;
            dsp.synthesis_init(info);
            block.init(dsp);
            short[] out = new short[1 << 16];
            int size = 0;
            float[][][] pcm = new float[1][][];
            int[] index = new int[channels];
            boolean ended = false;
            while (!ended) {
                int result = sync.pageout(page);
                if (result == 0) {
                    if (!more.getAsBoolean()) ended = true;
                } else if (result == 1) {
                    stream.pagein(page);
                    while (true) {
                        int r = stream.packetout(packet);
                        if (r == 0) break;
                        if (r < 0) continue; // a gap in the data: carry on from the next good packet
                        if (block.synthesis(packet) == 0) dsp.synthesis_blockin(block);
                        int samples;
                        while ((samples = dsp.synthesis_pcmout(pcm, index)) > 0) {
                            if (size + samples > maxSamples) throw new IOException("longer than " + maxSeconds + " s");
                            if (size + samples > out.length) out = java.util.Arrays.copyOf(out, Math.max(out.length * 2, size + samples));
                            for (int i = 0; i < samples; i++) {
                                float mixed = 0;
                                for (int c = 0; c < channels; c++) mixed += pcm[0][c][index[c] + i];
                                out[size++] = (short) Math.max(-32768, Math.min(32767, (int) (mixed / channels * 32767f)));
                            }
                            dsp.synthesis_read(samples);
                        }
                    }
                    if (page.eos() != 0) ended = true;
                }
            }
            if (size == 0) throw new IOException("Ogg file has no audio");
            return toMono48k(java.util.Arrays.copyOf(out, size), 1, info.rate);
        } finally {
            stream.clear();
            block.clear();
            dsp.clear();
            info.clear();
            sync.clear();
        }
    }

    private static short[] decodeWav(byte[] bytes, int maxSeconds) throws IOException {
        try (AudioInputStream source = AudioSystem.getAudioInputStream(new ByteArrayInputStream(bytes))) {
            AudioFormat in = source.getFormat();
            check(in.getChannels(), in.getSampleRate());
            AudioFormat pcm16 = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, in.getSampleRate(), 16,
                    in.getChannels(), in.getChannels() * 2, in.getSampleRate(), false);
            try (AudioInputStream converted = AudioSystem.getAudioInputStream(pcm16, source)) {
                long maxBytes = (long) maxSeconds * Math.round(in.getSampleRate()) * in.getChannels() * 2;
                // a whole frame more than allowed: a sound stream won't read part of a frame
                byte[] raw = converted.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxBytes + in.getChannels() * 2L));
                if (raw.length > maxBytes) throw new IOException("longer than " + maxSeconds + " s");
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
        return toShorts(new Resampler(rate, RATE).process(mono));
    }

    private static short[] toShorts(float[] in) {
        short[] out = new short[in.length];
        for (int i = 0; i < in.length; i++) {
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(in[i])));
        }
        return out;
    }
}
