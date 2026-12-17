package com.sneakysoundclient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    private static Path wav(Path dir, float rate, int channels, int frames) throws IOException {
        Path file = dir.resolve("t" + (int) rate + "-" + channels + ".wav");
        AudioFormat format = new AudioFormat(rate, 16, channels, true, false);
        AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(new byte[frames * channels * 2]), format, frames),
                AudioFileFormat.Type.WAVE, file.toFile());
        return file;
    }

    @Test
    void oddRatesChannelsAndLengthsAreTurnedDown(@TempDir Path dir) throws Exception {
        assertEquals(48_000, AudioDecoder.decode(wav(dir, 48_000, 1, 48_000)).length);
        assertThrows(IOException.class, () -> AudioDecoder.decode(wav(dir, 1_000_000, 1, 100)), "sample rate");
        assertThrows(IOException.class, () -> AudioDecoder.decode(wav(dir, 4_000, 1, 100)), "sample rate");
        assertThrows(IOException.class, () -> AudioDecoder.decode(wav(dir, 48_000, 1, 48_000 * 3), 2), "3 s over a 2 s limit");
        Path ogg = Path.of(getClass().getResource("/tone-44k-stereo.ogg").toURI());
        assertThrows(IOException.class, () -> AudioDecoder.decode(ogg, 1), "2 s over a 1 s limit");
    }
}
