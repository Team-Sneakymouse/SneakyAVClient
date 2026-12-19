package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioKeyTest {

    private final AtomicInteger clicks = new AtomicInteger(2);

    private boolean take(boolean alt, boolean setupFinished) {
        return AudioKey.take(alt, () -> setupFinished, () -> clicks.getAndUpdate(n -> Math.max(0, n - 1)) > 0);
    }

    @Test
    void thePressesAreTakenAndOpenTheMenuOnce() {
        assertTrue(take(false, true));
        assertEquals(0, clicks.get());
        assertFalse(take(false, true));
    }

    @Test
    void voiceChatsShortcutsAndItsSetupKeepThePress() {
        assertFalse(take(true, true));
        assertFalse(take(false, false));
        assertEquals(2, clicks.get(), "not consumed");
    }
}
