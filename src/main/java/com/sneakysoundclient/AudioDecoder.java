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
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * Decodes a cached ogg/wav to 48 kHz mono 16-bit PCM, streaming: the file is read a few KiB at a time, and each block
 * is downmixed, resampled and stored as it comes, so nothing but the result ({@link Pcm}, within its budget) grows
 * with the track. Files over {@link #MAX_SECONDS} long, or with a sample rate or channel count outside what real audio
 * uses, are turned down as soon as that's known. {@code cancelled} is checked as it goes.
 */
public final class AudioDecoder {

    public static final int RATE = 48_000;
    /** The server's own default limit (audio.max-seconds). */
    static final int MAX_SECONDS = 600;
    static final int MIN_RATE = 8_000;
    static final int MAX_RATE = 192_000;
    static final int MAX_CHANNELS = 8;
    private static final int READ = 4096;

    static Pcm decode(Path file) throws IOException {
        return decode(file, MAX_SECONDS, () -> false);
    }

    static Pcm decode(Path file, int maxSeconds, BooleanSupplier cancelled) throws IOException {
        Pcm.Builder out = new Pcm.Builder(cancelled);
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            boolean wav = file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".wav");
            if (wav) decodeWav(in, maxSeconds, out);
            else decodeOgg(in, maxSeconds, out);
            if (out.length() == 0) throw new IOException("no audio in it");
            return out.finish();
        } finally {
            out.abandon(); // does nothing once finished
        }
    }

    private static void check(int channels, float rate) throws IOException {
        if (channels < 1 || channels > MAX_CHANNELS) throw new IOException(channels + " channels");
        if (!(rate >= MIN_RATE && rate <= MAX_RATE)) throw new IOException("sample rate " + rate);
    }

    /** Mono samples at the file's rate, in blocks: resampled to 48 kHz on the way into {@code out}. */
    private static final class Mono {
        private final Resampler resampler;
        private final Pcm.Builder out;
        private final long maxFrames;
        private final int maxSeconds;
        private long frames;

        Mono(int rate, int maxSeconds, Pcm.Builder out) {
            this.resampler = rate == RATE ? null : new Resampler(rate, RATE);
            this.out = out;
            this.maxFrames = (long) maxSeconds * rate;
            this.maxSeconds = maxSeconds;
        }

        void push(float[] block, int length) throws IOException {
            frames += length;
            if (frames > maxFrames) throw new IOException("longer than " + maxSeconds + " s");
            if (resampler == null) {
                for (int i = 0; i < length; i++) out.put(block[i]);
            } else {
                resampler.push(block, length, out);
            }
        }

        void finish() throws IOException {
            if (resampler != null) resampler.finish(out);
        }
    }

    /**
     * Ogg Vorbis through JOrbis, the same pure-Java decoder the server uses. Not stb_vorbis: Minecraft's LWJGL allocates
     * its output on a different heap than LibCStdlib.free releases, which corrupted the native heap and crashed the game.
     */
    private static void decodeOgg(InputStream in, int maxSeconds, Pcm.Builder pcmOut) throws IOException {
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
        try {
            if (!feed(sync, in) || sync.pageout(page) != 1) throw new IOException("not an Ogg file");
            stream.init(page.serialno());
            if (stream.pagein(page) < 0 || stream.packetout(packet) != 1) throw new IOException("broken Ogg header");
            checkComment(packet);
            if (info.synthesis_headerin(comment, packet) < 0) throw new IOException("not an Ogg Vorbis file");
            check(info.channels, info.rate);
            int headers = 1;
            while (headers < 3) {
                int result = sync.pageout(page);
                if (result == 0) {
                    if (!feed(sync, in)) throw new IOException("Ogg file ends inside its headers");
                } else if (result == 1) {
                    stream.pagein(page);
                    while (headers < 3) {
                        int r = stream.packetout(packet);
                        if (r == 0) break;
                        if (r < 0) throw new IOException("broken Vorbis header");
                        checkComment(packet); // any header packet that says it's comments
                        if (info.synthesis_headerin(comment, packet) < 0) throw new IOException("broken Vorbis header");
                        headers++;
                    }
                }
            }
            int channels = info.channels;
            Mono mono = new Mono(info.rate, maxSeconds, pcmOut);
            dsp.synthesis_init(info);
            block.init(dsp);
            float[][][] pcm = new float[1][][];
            int[] index = new int[channels];
            float[] mixed = new float[READ];
            boolean ended = false;
            while (!ended) {
                int result = sync.pageout(page);
                if (result == 0) {
                    if (!feed(sync, in)) ended = true;
                } else if (result == 1) {
                    stream.pagein(page);
                    while (true) {
                        int r = stream.packetout(packet);
                        if (r == 0) break;
                        if (r < 0) continue; // a gap in the data: carry on from the next good packet
                        if (block.synthesis(packet) == 0) dsp.synthesis_blockin(block);
                        int samples;
                        while ((samples = dsp.synthesis_pcmout(pcm, index)) > 0) {
                            int n = Math.min(samples, mixed.length);
                            for (int i = 0; i < n; i++) {
                                float sum = 0;
                                for (int c = 0; c < channels; c++) sum += pcm[0][c][index[c] + i];
                                mixed[i] = Math.max(-32768f, Math.min(32767f, sum / channels * 32767f));
                            }
                            mono.push(mixed, n);
                            dsp.synthesis_read(n);
                        }
                    }
                    if (page.eos() != 0) ended = true;
                }
            }
            mono.finish();
        } finally {
            stream.clear();
            block.clear();
            dsp.clear();
            info.clear();
            sync.clear();
        }
    }

    private static boolean feed(SyncState sync, InputStream in) throws IOException {
        int at = sync.buffer(READ);
        int n = in.read(sync.data, at, READ);
        if (n <= 0) return false;
        sync.wrote(n);
        return true;
    }

    /**
     * The Vorbis comment header's lengths, checked against the packet before JOrbis allocates what they say: a vendor
     * string, a count of comments and each comment's length, all of which must fit in the packet.
     */
    static void checkComment(Packet packet) throws IOException {
        byte[] data = packet.packet_base;
        int at = packet.packet + 7; // type byte and "vorbis"
        int end = packet.packet + packet.bytes;
        if (packet.bytes < 7 || data[packet.packet] != 3) return; // not a comment header: JOrbis turns it down
        long vendor = u32(data, at, end);
        at += 4;
        if (vendor > end - at) throw new IOException("broken Vorbis comment header");
        at += (int) vendor;
        long count = u32(data, at, end);
        at += 4;
        if (count > (end - at) / 4) throw new IOException("broken Vorbis comment header");
        for (long i = 0; i < count; i++) {
            long length = u32(data, at, end);
            at += 4;
            if (length > end - at) throw new IOException("broken Vorbis comment header");
            at += (int) length;
        }
    }

    private static long u32(byte[] data, int at, int end) throws IOException {
        if (at < 0 || end - at < 4) throw new IOException("broken Vorbis comment header");
        return (data[at] & 0xFFL) | (data[at + 1] & 0xFFL) << 8 | (data[at + 2] & 0xFFL) << 16 | (data[at + 3] & 0xFFL) << 24;
    }

    private static void decodeWav(InputStream file, int maxSeconds, Pcm.Builder out) throws IOException {
        try (AudioInputStream source = AudioSystem.getAudioInputStream(file)) {
            AudioFormat in = source.getFormat();
            check(in.getChannels(), in.getSampleRate());
            int channels = in.getChannels();
            AudioFormat pcm16 = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, in.getSampleRate(), 16,
                    channels, channels * 2, in.getSampleRate(), false);
            try (AudioInputStream converted = AudioSystem.getAudioInputStream(pcm16, source)) {
                Mono mono = new Mono(Math.round(in.getSampleRate()), maxSeconds, out);
                int frameBytes = channels * 2;
                byte[] raw = new byte[READ * frameBytes];
                float[] mixed = new float[READ];
                int filled = 0;
                while (true) {
                    int n = converted.read(raw, filled, raw.length - filled);
                    if (n < 0) break;
                    filled += n;
                    int frames = filled / frameBytes;
                    for (int f = 0; f < frames; f++) {
                        int sum = 0;
                        for (int c = 0; c < channels; c++) {
                            int i = (f * channels + c) * 2;
                            sum += (short) ((raw[i] & 0xFF) | (raw[i + 1] << 8));
                        }
                        mixed[f] = (float) sum / channels;
                    }
                    mono.push(mixed, frames);
                    int rest = filled - frames * frameBytes;
                    System.arraycopy(raw, frames * frameBytes, raw, 0, rest);
                    filled = rest;
                }
                mono.finish();
            }
        } catch (javax.sound.sampled.UnsupportedAudioFileException e) {
            throw new IOException(e);
        }
    }
}
