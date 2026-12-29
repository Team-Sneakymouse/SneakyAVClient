package com.sneakyav.client.audio;

import org.concentus.OpusApplication;
import org.concentus.OpusEncoder;
import org.concentus.OpusException;

/**
 * Encodes the singer's mic frames (unchanged) and sends them as VOCAL, stamped with the track position heard: only while
 * the karaoke track is actually playing, and only to the server that sent its PLAY.
 */
public final class Karaoke {

    /** The play the encoder's state is for: its token, not the play (nothing more is kept alive). */
    private static Object encoderFor;
    private static OpusEncoder encoder;
    private static final byte[] OUT = new byte[1275]; // max Opus packet

    /** On disconnect: no encoder state outlives the connection its play came on. */
    public static synchronized void reset() {
        encoder = null;
        encoderFor = null;
    }

    /** Whether an encoder is kept. For tests. */
    static synchronized boolean hasEncoder() {
        return encoder != null;
    }

    /** Whether the player sings to a track now, so their microphone is needed. Any thread. */
    public static boolean singing() {
        return Playback.karaoke() != null;
    }

    /** Called from the voice chat's microphone thread with each 960-sample mic frame. */
    public static synchronized void onMicFrame(short[] audio) {
        Playback play = Playback.karaoke();
        if (play == null || audio == null || audio.length != Playback.FRAME) return;
        try {
            if (encoder == null || encoderFor != play.token) {
                encoder = new OpusEncoder(48_000, 1, OpusApplication.OPUS_APPLICATION_AUDIO);
                encoder.setBitrate(64_000);
                encoderFor = play.token;
            }
            long trackSample = play.positionAt(System.nanoTime())
                    - Config.karaokeLatencyMs * 48L - Playback.FRAME;
            int len = encoder.encode(audio, 0, Playback.FRAME, OUT, 0, OUT.length);
            if (len <= 0) return;
            byte[] opus = java.util.Arrays.copyOf(OUT, len);
            play.sendWhileAudible(AudioModule.bytes(AudioModule.VOCAL, out -> {
                out.writeLong(play.playId);
                out.writeLong(trackSample);
                out.writeShort(opus.length);
                out.write(opus);
            }));
        } catch (OpusException e) {
            AudioModule.LOGGER.warn("Opus encode failed: {}", e.toString());
        }
    }
}
