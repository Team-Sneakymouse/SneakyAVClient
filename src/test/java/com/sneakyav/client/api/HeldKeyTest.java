package com.sneakyav.client.api;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HeldKeyTest {
    @Test
    void aKeyPressedWhileTypingIsALetterButOneHeldGoesOn() {
        assertTrue(HeldKey.held(false, true, false));
        assertFalse(HeldKey.held(false, true, true));
        assertTrue(HeldKey.held(true, true, true));
        assertFalse(HeldKey.held(true, false, false));
    }
}
