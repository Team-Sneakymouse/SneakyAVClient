package com.sneakyav.client.voice;

import com.sneakyav.protocol.VoicePacket;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class DenoiserTest {
    /** noisy-voice.raw is 2 s of made-up voice in noise; noisy-voice.rnnoise is what RNNoise 0.1 in C makes of it. Both 16-bit, 48 kHz. */
    private static short[] samples(String name) throws Exception {
        try (InputStream in = DenoiserTest.class.getResourceAsStream("/fixtures/" + name)) {
            byte[] all = in.readAllBytes();
            short[] s = new short[all.length / 2];
            ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s);
            return s;
        }
    }

    @Test
    void itSoundsLikeTheOriginal() throws Exception {
        short[] noisy = samples("noisy-voice.raw"), theirs = samples("noisy-voice.rnnoise");
        Denoiser d = new Denoiser();
        double off = 0, all = 0;
        for (int at = 0; at < noisy.length; at += VoicePacket.FRAME_SAMPLES) {
            short[] frame = Arrays.copyOfRange(noisy, at, at + VoicePacket.FRAME_SAMPLES);
            d.clean(frame);
            for (int i = 0; i < frame.length; i++) {
                off += Math.pow(frame[i] - theirs[at + i], 2);
                all += Math.pow(theirs[at + i], 2);
            }
        }
        assertTrue(all > 0);
        double db = 10 * Math.log10(off / all);
        assertTrue(db < -40, "differs by " + db + " dB");
    }

    @Test
    void aFanGoesAndSilenceStaysSilent() {
        Denoiser d = new Denoiser();
        short[] frame = new short[VoicePacket.FRAME_SAMPLES];
        d.clean(frame);
        assertEquals(Level.SILENT, Level.of(frame));
        Random random = new Random(1);
        float before = 0, after = 0;
        double rumble = 0;
        for (int n = 0; n < 100; n++) {
            for (int i = 0; i < frame.length; i++) {
                rumble = .98 * rumble + random.nextGaussian();
                frame[i] = (short) (140 * rumble + 100 * random.nextGaussian());
            }
            before = Level.of(frame);
            d.clean(frame);
            after = Level.of(frame);
        }
        assertTrue(after < before - 20, before + " dB to " + after + " dB");
    }
}
