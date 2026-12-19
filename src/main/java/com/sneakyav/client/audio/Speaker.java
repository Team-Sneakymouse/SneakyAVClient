package com.sneakyav.client.audio;

/** What the engine plays through: OpenAL ({@link AlSpeaker}), or a stand-in in tests. Only the engine's thread uses it. */
interface Speaker extends AutoCloseable {

    /** Frames a second. */
    int RATE = AudioDecoder.RATE;

    /** The sound device's own clock. */
    long nanos();

    /** Whether the device is still there. */
    boolean connected();

    /** Where the listener is and looks: position, forward and up, three each. */
    void listener(float[] pose);

    /** A new voice, or null if there's no room for one. */
    Voice open();

    @Override
    void close();

    interface Voice extends AutoCloseable {
        /** Heard from everywhere, with no direction. */
        void flat();

        /** Heard from a point, fading in a straight line to nothing at {@code range}. */
        void at(double x, double y, double z, float range);

        /** Blocks that can be queued now. */
        int room();

        /** {@link VoiceTrack#BLOCK} samples, after those queued before. This and {@link #start} throw if it can't. */
        void queue(float[] block);

        /** Plays what's queued from device frame {@code frame} on. */
        void start(long frame);

        /** How loud it is as a whole, 0 to 1: on what's queued already too. */
        void gain(float gain);

        /** Whether any of it has been heard. */
        boolean started();

        /** Whether it has played everything queued since its start. */
        boolean dry();

        @Override
        void close();
    }

    /** The device frame at {@code nanos} on the device's clock. Doesn't overflow for longer than anything stays on. */
    static long frame(long nanos) {
        return Math.floorDiv(nanos * 3, 62_500L);
    }

    /** When {@code frame} starts. */
    static long nanos(long frame) {
        return Math.ceilDiv(frame * 62_500L, 3L);
    }
}
