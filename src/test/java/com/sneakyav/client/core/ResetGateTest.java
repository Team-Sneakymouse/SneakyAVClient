package com.sneakyav.client.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResetGateTest {
    private static final long S = 1_000_000_000L;

    @Test
    void oneAtOnceThenTheRestPutOffAndMerged() {
        ResetGate g = new ResetGate();
        assertEquals(0, g.arrived(10 * S));
        assertEquals(S / 2, g.arrived(10 * S + S / 2)); // too soon: scheduled for the end of the gap
        assertEquals(-1, g.arrived(10 * S + S * 6 / 10)); // and more join it
        assertEquals(-1, g.arrived(10 * S + S * 7 / 10));
        assertTrue(g.due(g.session(), 11 * S));
        assertFalse(g.due(g.session(), 11 * S)); // runs once
        assertEquals(S, g.arrived(11 * S)); // the gap counts from the one that ran
    }

    @Test
    void aDisconnectCancelsWhatWasPending() {
        ResetGate g = new ResetGate();
        g.arrived(0);
        g.arrived(S / 10);
        int session = g.session();
        g.newSession();
        assertFalse(g.due(session, S));
        assertEquals(0, g.arrived(5 * S));
    }
}
