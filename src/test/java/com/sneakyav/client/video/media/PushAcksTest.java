package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PushAcksTest {
    private static VideoMessage.Segment chunk(int screen, int offset, int total, int n, long tag) {
        return new VideoMessage.Segment(screen, "s", 0, offset, total, tag, new byte[n]);
    }

    @Test
    void acksEvery64KiBAndAtEachSegmentsEndWithTheLastChunksTag() {
        PushAcks a = new PushAcks();
        assertNull(a.chunk(chunk(1, 0, -1, 40_000, 5), 0)); // nothing before a MARK
        assertEquals(new VideoMessage.Ack(7, 0, 7), a.mark(7)); // what came before the MARK doesn't count
        assertNull(a.chunk(chunk(1, 0, 100_000, 32_768, 11), 0));
        assertEquals(new VideoMessage.Ack(7, 65_536, 12), a.chunk(chunk(1, 32_768, 100_000, 32_768, 12), 0));
        assertEquals(new VideoMessage.Ack(7, 100_000, 13), a.chunk(chunk(1, 65_536, 100_000, 34_464, 13), 0)); // its end
        assertNull(a.chunk(chunk(1, 0, 10, 0, 99), 0)); // an empty chunk changes nothing
        assertEquals(new VideoMessage.Ack(9, 0, 9), a.mark(9)); // a new session counts from zero
        assertEquals(new VideoMessage.Ack(9, 10, 21), a.chunk(chunk(1, 0, 10, 10, 21), 0));
        a.disconnected();
        assertNull(a.chunk(chunk(1, 0, 10, 10, 22), 0));
    }

    @Test
    void bytesOfAnAbandonedSegmentOrAScreenThatWentAreAckedWithinAQuarterSecond() {
        PushAcks a = new PushAcks();
        a.mark(3);
        long ms = 1_000_000;
        assertNull(a.chunk(chunk(1, 0, 500_000, 32_768, 41), 0)); // a screen that is then dropped: still counted
        assertNull(a.chunk(chunk(2, 0, 500_000, 1_000, 42), 100 * ms));
        assertNull(a.due(100 * ms));
        assertNull(a.due(PushAcks.FLUSH_NANOS - 1));
        assertEquals(new VideoMessage.Ack(3, 33_768, 42), a.due(PushAcks.FLUSH_NANOS)); // timed from the oldest unacked byte
        assertNull(a.due(10_000 * ms)); // nothing new
        assertNull(a.chunk(chunk(2, 1_000, 500_000, 1_000, 43), 10_000 * ms));
        assertNull(a.due(10_000 * ms + PushAcks.FLUSH_NANOS - 1));
        assertEquals(new VideoMessage.Ack(3, 34_768, 43), a.due(10_000 * ms + PushAcks.FLUSH_NANOS));
    }
}
