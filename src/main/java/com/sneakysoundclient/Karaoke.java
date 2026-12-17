package com.sneakysoundclient;

import org.concentus.OpusApplication;
import org.concentus.OpusEncoder;
import org.concentus.OpusException;

/**
 * Encodes the singer's mic frames (unchanged) and sends them as VOCAL, stamped with the track position heard: only while
 * the karaoke track is actually playing, and only to the server that sent its PLAY.
 */
public final class Karaoke {

    private static long encoderPlayId = Long.MIN_VALUE;
    private static OpusEncoder encoder;
    private static final byte[] OUT = new byte[1275]; // max Opus packet

    /** Called from SVC's audio thread with each 960-sample mic frame. */
    public static synchronized void onMicFrame(short[] audio) {
        Playback play = Playback.karaoke();
        if (play == null || audio == null || audio.length != Playback.FRAME) return;
        if (!SneakySoundClient.CLOCK.isSynced()) return;
        try {
            if (encoder == null || encoderPlayId != play.playId) {
                encoder = new OpusEncoder(48_000, 1, OpusApplication.OPUS_APPLICATION_AUDIO);
                encoder.setBitrate(64_000);
                encoderPlayId = play.playId;
            }
            long trackSample = play.positionAt(SneakySoundClient.CLOCK.serverNow())
                    - Config.karaokeLatencyMs * 48L - Playback.FRAME;
            int len = encoder.encode(audio, 0, Playback.FRAME, OUT, 0, OUT.length);
            if (len <= 0) return;
            byte[] opus = java.util.Arrays.copyOf(OUT, len);
            SneakySoundClient.sendOn(play.connection, SneakySoundClient.bytes(SneakySoundClient.VOCAL, out -> {
                out.writeLong(play.playId);
                out.writeLong(trackSample);
                out.writeShort(opus.length);
                out.write(opus);
            }));
        } catch (OpusException e) {
            SneakySoundClient.LOGGER.warn("Opus encode failed: {}", e.toString());
        }
    }
}
