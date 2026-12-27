package com.sneakyav.client;

import java.util.Locale;

/**
 * Which server the player is on, for what they allow one server and not another (the microphone). It is the address the
 * connection was made to, also after a server sent the player on to another one. Unknown is empty, and allows nothing.
 * Client thread.
 */
public final class ServerIdentity {
    private static String next = "", name = "";
    private static Object connection;

    private ServerIdentity() { }

    public static void connecting(String host, int port) {
        next = host.toLowerCase(Locale.ROOT) + ":" + port;
    }

    /** The server behind {@code current}, the connection in use. An address counts for the first connection after it only. */
    static String of(Object current) {
        if (current == null) return "";
        if (current != connection) {
            connection = current;
            name = next;
            next = "";
        }
        return name;
    }
}
