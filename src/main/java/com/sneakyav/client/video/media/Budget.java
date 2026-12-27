package com.sneakyav.client.video.media;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A client-wide memory budget in bytes, shared by every screen: what a server can make this client hold is bounded
 * by the budget, not by the number of screens times the per-screen limits. Thread-safe.
 */
public final class Budget {
    private final String name;
    private final long capacity;
    private final AtomicLong used = new AtomicLong();

    public Budget(String name, long capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity");
        this.name = name;
        this.capacity = capacity;
    }

    /** Takes {@code bytes} if they fit; false (and nothing taken) if not. */
    public boolean tryReserve(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException("negative");
        while (true) {
            long u = used.get();
            if (u + bytes > capacity) return false;
            if (used.compareAndSet(u, u + bytes)) return true;
        }
    }

    public void release(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException("negative");
        long left = used.addAndGet(-bytes);
        if (left < 0) throw new IllegalStateException(name + " budget released more than reserved");
    }

    public long used() {
        return used.get();
    }

    public long capacity() {
        return capacity;
    }

    @Override
    public String toString() {
        return name + " " + (used.get() >> 20) + "/" + (capacity >> 20) + " MiB";
    }
}
