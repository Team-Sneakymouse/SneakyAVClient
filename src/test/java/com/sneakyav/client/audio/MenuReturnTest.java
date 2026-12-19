package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MenuReturnTest {

    @Test
    void ourMenuComesBackOnlyAfterVoiceChatsScreensCloseToTheGame() {
        MenuReturn back = new MenuReturn();
        assertFalse(back.closed(null, false), "we opened nothing");
        back.opened();
        assertFalse(back.closed("speaker", true));
        assertFalse(back.closed("a screen it went on to", true));
        assertTrue(back.closed(null, false));
        assertFalse(back.closed(null, false), "once");

        back.opened();
        assertFalse(back.closed("our menu, by its Back button", false));
        assertFalse(back.closed(null, false), "closed from there, it stays closed");
    }

    @Test
    void aNewConnectionDoesntBringTheMenuBack() {
        MenuReturn back = new MenuReturn();
        back.opened();
        back.forget();
        assertFalse(back.closed(null, false));
    }
}
