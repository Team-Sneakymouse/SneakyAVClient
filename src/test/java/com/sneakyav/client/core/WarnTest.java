package com.sneakyav.client.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WarnTest {
    @Test
    void serverTextIsPrintableAndShort() {
        assertEquals("a?[31mb?c", Warn.text("a\u001b[31mb\nc"));
        assertEquals("x?y", Warn.text("x\u202Ey")); // bidi override
        String long_ = Warn.text("z".repeat(1000));
        assertTrue(long_.length() <= 161 && long_.endsWith("…"), long_);
    }
}
