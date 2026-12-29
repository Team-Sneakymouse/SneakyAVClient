package com.sneakyav.client.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HeldKeyTest {
    @Test
    void aKeyPressedWhileTypingIsALetterButOneHeldGoesOn() {
        assertTrue(HeldKey.held(false, false, true, false));
        assertFalse(HeldKey.held(false, false, true, true));
        assertFalse(HeldKey.held(false, true, true, false), "the chat closed before the key was let go");
        assertTrue(HeldKey.held(true, true, true, true));
        assertFalse(HeldKey.held(true, true, false, false));
    }
}
