package com.sneakyav.client.core;

import org.slf4j.Logger;

import java.util.LinkedHashMap;
import java.util.Map;

/** Log lines with text a server sent: made printable and short, and each kind at most once per 10 s. */
public final class Warn {
    private Warn() { }

    private static final long EVERY_NANOS = 10_000_000_000L;
    private static final Map<String, Long> last = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > 128;
        }
    };

    /** {@code o} as text fit for a log line: control characters replaced, at most 160 characters. */
    public static String text(Object o) {
        String s = String.valueOf(o);
        StringBuilder b = new StringBuilder(Math.min(s.length(), 161));
        for (int i = 0; i < s.length() && b.length() < 160; i++) {
            char c = s.charAt(i);
            b.append(Character.isISOControl(c) || Character.getType(c) == Character.FORMAT ? '?' : c);
        }
        if (s.length() > 160) b.append('…');
        return b.toString();
    }

    /** Logs a warning unless one with the same {@code key} was logged in the last 10 s; arguments go through {@link #text}. */
    public static void warn(Logger log, String key, String format, Object... args) {
        if (due(key)) log.warn(format, safe(args));
    }

    /** The same at info level. */
    public static void info(Logger log, String key, String format, Object... args) {
        if (due(key)) log.info(format, safe(args));
    }

    private static boolean due(String key) {
        long now = System.nanoTime();
        synchronized (last) {
            Long t = last.get(key);
            if (t != null && now - t < EVERY_NANOS) return false;
            last.put(key, now);
            return true;
        }
    }

    private static Object[] safe(Object[] args) {
        Object[] safe = new Object[args.length];
        for (int i = 0; i < args.length; i++) safe[i] = args[i] instanceof Number ? args[i] : text(args[i]);
        return safe;
    }
}
