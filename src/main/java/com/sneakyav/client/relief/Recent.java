package com.sneakyav.client.relief;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Keeps what was used last within a number of bytes, and lets the rest go. */
final class Recent<T> {
    /** By identity: what is kept here may compare itself by its fields. */
    private record Key(Object of) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && key.of == of;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(of);
        }
    }

    private final long most;
    private final Consumer<T> free;
    private final LinkedHashMap<Key, Long> held = new LinkedHashMap<>(16, 0.75f, true);
    private long bytes;

    Recent(long most, Consumer<T> free) {
        this.most = most;
        this.free = free;
    }

    /** {@code of}, which takes {@code size} bytes, is in use: it goes last, and is never what is freed now. */
    synchronized void used(T of, long size) {
        Long before = held.put(new Key(of), size);
        bytes += size - (before == null ? 0 : before);
        Iterator<Map.Entry<Key, Long>> oldest = held.entrySet().iterator();
        while (bytes > most && held.size() > 1) {
            Map.Entry<Key, Long> next = oldest.next();
            oldest.remove();
            bytes -= next.getValue();
            @SuppressWarnings("unchecked") T old = (T) next.getKey().of();
            free.accept(old);
        }
    }

    synchronized void forget(T of) {
        Long size = held.remove(new Key(of));
        if (size != null) bytes -= size;
    }

    synchronized long bytes() {
        return bytes;
    }
}
