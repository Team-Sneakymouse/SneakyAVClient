package com.sneakyav.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerIdentityTest {
    @Test
    void aServerIsTheAddressItsOwnConnectionWasMadeTo() {
        Object first = new Object(), second = new Object(), local = new Object();
        ServerIdentity.connecting("Play.Example.net", 25565);
        assertEquals("play.example.net:25565", ServerIdentity.of(first));
        assertEquals("play.example.net:25565", ServerIdentity.of(first), "a proxy moving the player keeps the connection");
        ServerIdentity.connecting("evil.example", 25565); // sent on by the first server
        assertEquals("evil.example:25565", ServerIdentity.of(second));
        assertEquals("", ServerIdentity.of(local), "not made through the connect screen");
        assertEquals("", ServerIdentity.of(null));
    }
}
