package com.sneakyav.client.voice;

import com.sneakyav.protocol.VoicePacket;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALC11;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.EXTDisconnect;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Where the player's voice comes from: {@link VoicePacket#FRAME_SAMPLES} samples at a time, 48 kHz mono. One thread. */
interface MicInput extends AutoCloseable {
    /** Waits for the next frame; false once there won't be any more (unplugged). */
    boolean read(short[] frame) throws InterruptedException;

    @Override
    void close();

    /** The microphone called {@code name}, or the system's default for an empty name or one that isn't there; null if there's none. */
    static MicInput open(String name) {
        String file = System.getProperty("sneakyav.voice.mic");
        if (file != null) return Recording.open(Path.of(file));
        long device = name.isEmpty() ? 0 : Device.openDevice(name);
        if (device == 0) device = Device.openDevice(null);
        return device == 0 ? null : new Device(device);
    }

    /** Names of the microphones there are. */
    static List<String> names() {
        List<String> names = org.lwjgl.openal.ALUtil.getStringList(0, ALC11.ALC_CAPTURE_DEVICE_SPECIFIER);
        return names == null ? List.of() : names;
    }

    final class Device implements MicInput {
        private static final long STALLED = 1_000_000_000L;
        private final long device;

        private Device(long device) {
            this.device = device;
            ALC11.alcCaptureStart(device);
        }

        private static long openDevice(String name) {
            return ALC11.alcCaptureOpenDevice(name, VoicePacket.SAMPLE_RATE, AL10.AL_FORMAT_MONO16, VoicePacket.FRAME_SAMPLES * 10);
        }

        @Override
        public boolean read(short[] frame) throws InterruptedException {
            long until = System.nanoTime() + STALLED;
            while (ALC10.alcGetInteger(device, ALC11.ALC_CAPTURE_SAMPLES) < frame.length) {
                // some drivers stop without saying so: opening it again is the way out, and it's never held for long
                if (ALC10.alcGetInteger(device, EXTDisconnect.ALC_CONNECTED) == 0 || System.nanoTime() - until > 0) return false;
                Thread.sleep(4);
            }
            ALC11.alcCaptureSamples(device, frame, frame.length);
            return true;
        }

        @Override
        public void close() {
            ALC11.alcCaptureStop(device);
            ALC11.alcCaptureCloseDevice(device);
        }
    }

    /**
     * For test machines without a microphone, {@code -Dsneakyav.voice.mic=<file>}: 48 kHz mono 16-bit samples (a 44-byte
     * WAV header is skipped), over and over at the speed they'd be spoken.
     */
    final class Recording implements MicInput {
        private final short[] samples;
        private int at;
        private long due = System.nanoTime();

        private Recording(short[] samples) {
            this.samples = samples;
        }

        private static Recording open(Path file) {
            try {
                ByteBuffer bytes = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN).position(44);
                short[] samples = new short[bytes.remaining() / 2];
                bytes.asShortBuffer().get(samples);
                return samples.length == 0 ? null : new Recording(samples);
            } catch (IOException | IllegalArgumentException e) {
                return null;
            }
        }

        @Override
        public boolean read(short[] frame) throws InterruptedException {
            due += JitterBuffer.FRAME_NANOS;
            long wait = due - System.nanoTime();
            if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
            for (int i = 0; i < frame.length; i++) frame[i] = samples[at++ % samples.length];
            at %= samples.length;
            return true;
        }

        @Override
        public void close() {
        }
    }
}
