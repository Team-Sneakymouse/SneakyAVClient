package com.sneakyav.client.core;

/**
 * Paces the server's RESET: at most one handled per {@link #GAP_NANOS}. One that comes sooner is put off to the end of
 * the gap (never dropped: the last RESET after a quick double reload must still be answered with HELLO), and any
 * more in the meantime join it. A new session or phase (join, reconfiguration, disconnect) cancels a pending one.
 * Client thread only.
 */
public final class ResetGate {
    public static final long GAP_NANOS = 1_000_000_000L;
    private long last = Long.MIN_VALUE / 2;
    private boolean pending;
    private int session;

    /**
     * A RESET arrived at {@code now}: 0 = handle it now; a positive number = schedule {@link #due} for that many
     * nanoseconds from now; -1 = one is already scheduled, nothing to do.
     */
    public long arrived(long now) {
        if (pending) return -1;
        long wait = last + GAP_NANOS - now;
        if (wait <= 0) {
            last = now;
            return 0;
        }
        pending = true;
        return wait;
    }

    /** The session a scheduled reset belongs to; pass it back to {@link #due}. */
    public int session() {
        return session;
    }

    /** A scheduled reset is due: true if it should run (still the same connection). */
    public boolean due(int scheduledIn, long now) {
        if (!pending || scheduledIn != session) return false;
        pending = false;
        last = now;
        return true;
    }

    /** A new session or phase (join, reconfiguration, disconnect): nothing pending applies any more. */
    public void newSession() {
        pending = false;
        session++;
    }
}
