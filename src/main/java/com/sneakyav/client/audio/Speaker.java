package com.sneakyav.client.audio;

/** What voices play through: OpenAL ({@link AlSpeaker}), or a stand-in in tests. Only the thread that opened it uses it. */
public interface Speaker extends AutoCloseable {

    /** Frames a second. */
    int RATE = AudioDecoder.RATE;

    /**
     * The device called {@code name}, or the system's default for an empty name or one that isn't there, with a context of
     * its own on this thread. Throws {@link IllegalStateException} if that can't be had.
     */
    static Speaker open(String name, AudioType type) {
        return AlSpeaker.open(name, type);
    }

    /** The sound device's own clock. */
    long nanos();

    /** Whether the device is still there. */
    boolean connected();

    /** Where the listener is and looks: position, forward and up, three each. */
    void listener(float[] pose);

    /** The room the listener is in: how long it rings, and how loud that is next to the sound itself. */
    record Room(float seconds, float level) {
        public static final Room NONE = new Room(0, 0);
    }

    /** How the listener's room echoes, for voices that {@link Voice#echo}. A device that can't has no echo. */
    default void room(Room room) {
    }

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

        /** How much of it goes into the listener's room, 0 to 1, whatever its distance and gain. */
        default void echo(float part) {
        }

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
