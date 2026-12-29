package com.sneakyav.client.voice;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static com.sneakyav.client.voice.JitterBuffer.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class JitterBufferTest {
    private static final long MS = 1_000_000;
    private final JitterBuffer buffer = new JitterBuffer();

    private void add(int seq, long ms) {
        buffer.add(seq, new byte[]{(byte) seq}, ms * MS);
    }

    private String next(long ms) {
        JitterBuffer.Next n = buffer.next(ms * MS);
        return n.kind() + (n.opus() == null ? "" : " " + n.opus()[0]);
    }

    @Test
    void framesComeOutInOrderAfterAShortWait() {
        assertEquals("SILENCE", next(0));
        add(8, 0);
        assertEquals("SILENCE", next(5), "one frame isn't enough to start on");
        add(7, 20);
        assertEquals("FRAME 7", next(20));
        assertEquals("FRAME 8", next(40));
    }

    @Test
    void aSongWaitsLongerThanAVoice() {
        buffer.least(JitterBuffer.SOUND);
        for (int i = 0; i < 3; i++) add(i, i * 20);
        assertEquals("SILENCE", next(45));
        add(3, 60);
        assertEquals("FRAME 0", next(60));
        assertEquals(JitterBuffer.SOUND, buffer.target());
    }

    @Test
    void aLoneFrameStillPlaysOnceTheWaitIsOver() {
        add(1, 0);
        assertEquals("FRAME 1", next(40));
    }

    @Test
    void aLostFrameComesFromTheOneAfterIt() {
        add(1, 0);
        add(3, 0);
        assertEquals("FRAME 1", next(0));
        assertEquals("RECOVER 3", next(20));
        assertEquals("FRAME 3", next(40));
        add(2, 41);
        assertEquals("CONCEAL", next(60), "2 came too late to be played");
    }

    @Test
    void twoLostFrames() {
        add(1, 0);
        add(4, 0);
        assertEquals("FRAME 1", next(0));
        assertEquals("CONCEAL", next(20));
        assertEquals("RECOVER 4", next(40));
        assertEquals("FRAME 4", next(60));
    }

    @Test
    void runningDryWaitsForTheSameFrameAndKeepsMoreInHand() {
        add(1, 0);
        add(2, 0);
        next(0);
        next(20);
        assertEquals("CONCEAL", next(40));
        assertEquals(JitterBuffer.VOICE + 1, buffer.target());
        add(3, 50);
        assertEquals("FRAME 3", next(60));
        for (int i = 0; i < JitterBuffer.MOST_CONCEALED; i++) assertEquals("CONCEAL", next(80 + i * 20));
        assertEquals("SILENCE", next(200));
        assertEquals("SILENCE", next(220));
    }

    @Test
    void anEndedTalkIsSilentAtOnceAndTheNextOneWaitsAgain() {
        add(1, 0);
        buffer.add(2, new byte[0], 0);
        assertEquals("FRAME 1", next(0));
        assertEquals("SILENCE", next(20));
        assertEquals(JitterBuffer.VOICE, buffer.target(), "an end isn't running dry");
        add(3, 1000);
        assertEquals("SILENCE", next(1000));
        add(4, 1020);
        assertEquals("FRAME 3", next(1020));
    }

    @Test
    void catchingUpNeverSkipsTheEnd() {
        for (int i = 1; i <= 6; i++) buffer.add(i, i == 2 ? new byte[0] : new byte[]{(byte) i}, 0);
        assertEquals("FRAME 1", next(0));
        assertEquals("SILENCE", next(20));
    }

    @Test
    void aSpeakerWhoStartsOverIsHeard() {
        add(9000, 0);
        add(9001, 0);
        next(0);
        add(0, 100);
        add(1, 100);
        assertEquals("FRAME 0", next(100));
    }

    /** A minute over a bad connection: 0 to 60 ms late, 2 % lost. */
    @Test
    void aBadConnectionStaysUnderstandableWithoutGrowingLate() {
        Random random = new Random(4);
        List<long[]> arrivals = new ArrayList<>();
        for (int i = 0; i < 3000; i++) if (random.nextInt(50) > 0) arrivals.add(new long[]{i * 20 + 30 + random.nextInt(60), i});
        arrivals.sort((a, b) -> Long.compare(a[0], b[0]));
        int at = 0, played = 0, worst = 0;
        for (long now = 0; now < 60_000; now += 20) {
            while (at < arrivals.size() && arrivals.get(at)[0] <= now) {
                int seq = (int) arrivals.get(at++)[1];
                buffer.add(seq, new byte[]{(byte) (seq >> 8), (byte) seq}, now * MS);
            }
            JitterBuffer.Next n = buffer.next(now * MS);
            if (n.kind() != FRAME) continue;
            played++;
            int seq = (n.opus()[0] & 0xFF) << 8 | n.opus()[1] & 0xFF;
            if (now > 5000) worst = Math.max(worst, (int) (now - seq * 20));
        }
        assertTrue(played > 2700, played + " of 3000 played whole");
        assertTrue(worst <= 260, "at most " + worst + " ms late");
    }
}
