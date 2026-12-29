package com.sneakyav.client.voice;

import com.sneakyav.protocol.VoicePacket;
import org.concentus.OpusApplication;
import org.concentus.OpusEncoder;
import org.concentus.OpusException;
import org.concentus.OpusSignal;

import java.util.Arrays;
import java.util.function.Consumer;

/** From a microphone frame to what is sent: the player's volume, whether they talk, and Opus. The mic thread's only. */
final class MicChain {
    /** Talking goes on this long after the voice was last loud enough, so ends of words aren't cut. */
    static final int HANG_FRAMES = 15;
    static final int BITRATE = 32_000;

    /** Whether the player talks: a key held, or loud enough and a little after. */
    static final class Gate {
        private int hang;

        /** {@code key} and {@code threshold} as for {@link MicChain#frame}. */
        boolean open(short[] frame, Boolean key, float threshold) {
            if (key != null) {
                hang = 0;
                return key;
            }
            if (Level.of(frame) >= threshold) {
                hang = HANG_FRAMES;
                return true;
            }
            return hang > 0 && hang-- > 0;
        }

        void close() {
            hang = 0;
        }
    }

    private final Gate gate = new Gate();
    private final OpusEncoder encoder;
    private final Consumer<VoicePacket.Mic> out;
    private final byte[] packet = new byte[VoicePacket.MAX_OPUS];
    private short[] before;
    private int seq;
    private boolean talking;
    private int mode;

    MicChain(Consumer<VoicePacket.Mic> out) {
        this.out = out;
        try {
            encoder = new OpusEncoder(VoicePacket.SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP);
        } catch (OpusException e) {
            throw new IllegalStateException(e);
        }
        encoder.setSignalType(OpusSignal.OPUS_SIGNAL_VOICE);
        encoder.setBitrate(BITRATE);
        encoder.setComplexity(5);
        // a rough copy of each frame in the next one, for when one is lost
        encoder.setUseInbandFEC(true);
        encoder.setPacketLossPercent(5);
    }

    /** Turns {@code frame} up or down by {@code db}; what gets too loud is rounded off instead of cut. */
    static void amplify(short[] frame, float db) {
        if (db != 0) scale(frame, Level.factor(db));
    }

    static void scale(short[] frame, float factor) {
        for (int i = 0; i < frame.length; i++) {
            float s = frame[i] * factor / 32768;
            float size = Math.abs(s);
            if (size > 0.8f) s = Math.copySign(0.8f + 0.2f * (float) Math.tanh((size - 0.8f) / 0.2f), s);
            frame[i] = (short) (s * 32767);
        }
    }

    /**
     * One frame, already amplified.
     *
     * @param key       whether a key says talk; null = by voice
     * @param threshold how loud, in dB, counts as talking when it's by voice
     */
    void frame(short[] frame, Boolean key, float threshold, int mode) {
        if (!gate.open(frame, key, threshold)) {
            silence();
            before = frame.clone();
            return;
        }
        this.mode = mode;
        if (!talking) {
            talking = true;
            encoder.resetState(); // nothing of an earlier talk is left in this one, which others may hear
            // the start of the first word came before it was loud enough
            if (key == null && before != null) send(before);
        }
        before = null;
        send(frame);
    }

    /** Ends the talk, if there is one. */
    void silence() {
        gate.close();
        before = null;
        if (!talking) return;
        talking = false;
        out.accept(new VoicePacket.Mic(seq++, mode, new byte[0]));
    }

    boolean talking() {
        return talking;
    }

    private void send(short[] frame) {
        try {
            int n = encoder.encode(frame, 0, VoicePacket.FRAME_SAMPLES, packet, 0, packet.length);
            if (n > 0) out.accept(new VoicePacket.Mic(seq++, mode, Arrays.copyOf(packet, n)));
        } catch (OpusException e) {
            throw new IllegalStateException(e);
        }
    }
}
