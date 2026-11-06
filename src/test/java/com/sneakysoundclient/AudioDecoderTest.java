package com.sneakysoundclient;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioDecoderTest {

    @Test
    void aStereo44kOggDecodesToMono48kInPureJava() throws Exception {
        Path file = Path.of(getClass().getResource("/tone-44k-stereo.ogg").toURI());
        short[] pcm = AudioDecoder.decode(file);
        // 2 s at 48 kHz.
        assertEquals(96_000, pcm.length, 200);
        // Still a 440 Hz tone: count rising zero crossings over the middle second.
        int crossings = 0;
        for (int i = 24_000; i < 72_000; i++) if (pcm[i - 1] < 0 && pcm[i] >= 0) crossings++;
        assertEquals(440, crossings, 3);
        int peak = 0;
        for (short v : pcm) peak = Math.max(peak, Math.abs(v));
        assertTrue(peak > 1000, "audible, peak " + peak);
    }
}
