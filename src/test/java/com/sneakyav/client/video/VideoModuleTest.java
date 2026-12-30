package com.sneakyav.client.video;

import com.sneakyav.client.core.ClockSync;
import com.sneakyav.client.video.decode.Natives;
import com.sneakyav.protocol.VideoMessage;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoModuleTest {
    /** Kept from run to run rather than a temporary folder: Windows doesn't delete a library that is loaded. */
    private static final Path cache = Path.of("build", "test-natives").toAbsolutePath();

    @Test
    void aScreensBoxHoldsAllFourCorners() {
        // right +4 x, up -4 x: origin and origin+right+up are both at x 10, but the screen spans x 6..14
        net.minecraft.world.phys.Vec3 o = new net.minecraft.world.phys.Vec3(10, 0, 0);
        net.minecraft.world.phys.AABB b = VideoScreen.bounds(o, new net.minecraft.world.phys.Vec3(4, 0, 0),
                new net.minecraft.world.phys.Vec3(-4, 2, 0));
        assertEquals(6, b.minX, 1e-9);
        assertEquals(14, b.maxX, 1e-9);
        assertEquals(0, b.minY, 1e-9);
        assertEquals(2, b.maxY, 1e-9);
    }

    @Test
    void aPlayWhoseOriginIsRefusedAddsNoScreen() throws Exception {
        try {
            Natives.dav1d(cache);
        } catch (Natives.Unavailable e) {
            Assumptions.abort("no bundled dav1d for this platform: " + e.getMessage());
        }
        List<VideoMessage> sent = new ArrayList<>();
        VideoModule m = new VideoModule(new ClockSync(), sent::add, c -> { }, () -> "127.0.0.1");
        m.init(cache);
        m.setEnabled(true);
        VideoMessage.Manifest manifest = new VideoMessage.Manifest("f", "AV01", 30, 1, 30, 1, true, false,
                List.of(new VideoMessage.Rendition("s", 640, 360, 100)));
        for (int id = 1; id <= VideoModule.MAX_SCREENS + 4; id++) {
            m.receive(new VideoMessage.Screen(id, VideoMessage.KIND_QUAD, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, List.of()));
            // an origin at another numeric address than the server's: refused
            m.receive(new VideoMessage.Play(id, manifest, VideoMessage.TRANSPORT_HTTP, "192.0.2.99", 25880, "/v/f/1", "tok", 0, "", 1));
        }
        assertEquals(0, m.screenCount());
        assertTrue(sent.stream().filter(x -> x instanceof VideoMessage.TransportFailed).count() >= VideoModule.MAX_SCREENS + 4);
    }

    static final VideoMessage.Manifest MANIFEST = new VideoMessage.Manifest("f", "AV01", 30, 1, 30, 1, true, false,
            List.of(new VideoMessage.Rendition("s", 640, 360, 100)));

    static VideoMessage.Screen quad(int id, double x) {
        return new VideoMessage.Screen(id, VideoMessage.KIND_QUAD, x, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, List.of());
    }

    /** A module with the decoder loaded and turned on, as after WELCOME; null if there's no dav1d here. */
    static VideoModule module(Path cache, List<VideoMessage> sent, String connectedHost) {
        try {
            Natives.dav1d(cache);
        } catch (Natives.Unavailable e) {
            Assumptions.abort("no bundled dav1d for this platform: " + e.getMessage());
        }
        VideoModule m = new VideoModule(new ClockSync(), sent::add, c -> { }, () -> connectedHost);
        m.init(cache);
        m.setEnabled(true);
        return m;
    }

    @Test
    void aPushScreenRedefinedHoldsNothingUntilTheNewOneWakes() {
        VideoModule m = module(cache, new ArrayList<>(), "127.0.0.1");
        m.receive(quad(1, 0));
        m.receive(new VideoMessage.Play(1, MANIFEST, VideoMessage.TRANSPORT_PUSH, "", 0, "/v/f/1", "", 0, "", 1));
        m.pushOf(1).setAsleep(false); // as if the screen were awake (that needs a GPU)
        m.receive(new VideoMessage.Segment(1, "s", 0, 0, 4000, 1L, new byte[2000]));
        assertTrue(m.pushBytesHeld() > 0);
        m.receive(quad(1, 500)); // moved far away: a new screen, not awake, takes the source over
        assertEquals(1, m.screenCount());
        assertEquals(0, m.pushBytesHeld(), "its buffers went back at once");
        m.receive(new VideoMessage.Segment(1, "s", 1, 0, 4000, 2L, new byte[2000]));
        assertEquals(0, m.pushBytesHeld(), "and it takes no chunks while asleep");
    }

    @Test
    void playsWhoseHostNameResolvesElsewhereLeaveNoScreens() throws Exception {
        List<VideoMessage> sent = new ArrayList<>();
        VideoModule m = module(cache, sent, "192.0.2.10"); // connected to an address localhost isn't
        java.util.concurrent.LinkedBlockingQueue<Runnable> client = new java.util.concurrent.LinkedBlockingQueue<>();
        m.clientThread = client::add;
        for (int id = 1; id <= 20; id++) {
            m.receive(quad(id, id * 10));
            m.receive(new VideoMessage.Play(id, MANIFEST, VideoMessage.TRANSPORT_HTTP, "localhost", 25880, "/v/f/1", "tok", 0, "", 1));
        }
        assertEquals(VideoModule.MAX_SCREENS, m.screenCount()); // placed while their names are looked up
        for (int i = 0; i < VideoModule.MAX_SCREENS; i++) {
            Runnable r = client.poll(10, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(r != null, "a lookup came back");
            r.run();
        }
        assertEquals(0, m.screenCount());
        assertEquals(VideoModule.MAX_SCREENS, sent.stream()
                .filter(x -> x instanceof VideoMessage.TransportFailed f && f.reason().equals(VideoModule.ORIGIN_REFUSED)).count(),
                "each told, in the same words whatever the lookup found");
    }

    @Test
    void aPlayWithAnUnknownTransportIsIgnored() {
        List<VideoMessage> sent = new ArrayList<>();
        VideoModule m = module(cache, sent, "127.0.0.1");
        m.receive(quad(1, 0));
        m.receive(new VideoMessage.Play(1, MANIFEST, 7, "", 0, "/v/f/1", "", 0, "", 1));
        assertEquals(0, m.screenCount());
        assertNull(m.pushOf(1));
        assertTrue(sent.isEmpty());
    }

    @Test
    void aDroppedFinalWantIsSentAgainSoTheServerConverges() {
        // frames every 50 ms: the screen wants s360, then pauses; the server drops the pause (its rate limit)
        String last = null, server = null;
        long lastAt = 0;
        int sent = 0;
        for (long now = 0; now <= 3000; now += 50) {
            String want = now < 100 ? "s360" : "";
            if (VideoScreen.wantDue(want, last, lastAt, now)) {
                sent++;
                if (!(want.isEmpty() && server != null && server.equals("s360") && now < 2000)) server = want; // the first pause is dropped
                last = want;
                lastAt = now;
            }
        }
        assertEquals("", server, "the pause got through when it was sent again");
        assertTrue(sent <= 4, "a repeat every 2 s, not every frame: " + sent);
    }

    @Test
    void theServerHearsAtOnceWhenVideoShowsOrStopsAndOnlyNowAndThenBetween() {
        boolean told = false;
        long at = 0;
        List<String> said = new ArrayList<>();
        for (long now = 0; now <= 4000; now += 50) {
            boolean shows = now >= 500 && now < 3000;
            if (VideoScreen.showingDue(shows, told, at, now)) {
                said.add((shows ? "on " : "off ") + now);
                told = shows;
                at = now;
            }
        }
        assertEquals(List.of("on 500", "on 1500", "on 2500", "off 3000"), said);
    }

    @Test
    void aPlayRefusedBecauseNoLookupCanBeQueuedLeavesNoScreen() {
        List<VideoMessage> sent = new ArrayList<>();
        VideoModule m = module(cache, sent, "127.0.0.1");
        m.originChecks = r -> {
            throw new java.util.concurrent.RejectedExecutionException("full");
        };
        m.clientThread = Runnable::run;
        m.receive(quad(1, 0));
        m.receive(new VideoMessage.Play(1, MANIFEST, VideoMessage.TRANSPORT_HTTP, "localhost", 25880, "/v/f/1", "tok", 0, "", 1));
        assertEquals(0, m.screenCount());
        assertEquals(List.of(new VideoMessage.TransportFailed(1, VideoMessage.TRANSPORT_HTTP, VideoModule.ORIGIN_REFUSED, 1)), sent);
    }

    @Test
    void aRefusedOriginEndsTheScreensOldPlaybackWithTheSameReason() {
        List<VideoMessage> sent = new ArrayList<>();
        VideoModule m = module(cache, sent, "127.0.0.1");
        m.receive(quad(1, 0));
        m.receive(new VideoMessage.Play(1, MANIFEST, VideoMessage.TRANSPORT_PUSH, "", 0, "/v/f/1", "", 0, "", 1));
        assertEquals(1, m.screenCount());
        m.receive(new VideoMessage.Play(1, MANIFEST, VideoMessage.TRANSPORT_HTTP, "192.0.2.99", 25880, "/v/f/1", "tok", 0, "", 1));
        assertEquals(0, m.screenCount(), "the old push playback doesn't carry on");
        assertEquals(new VideoMessage.TransportFailed(1, VideoMessage.TRANSPORT_HTTP, VideoModule.ORIGIN_REFUSED, 1), sent.getLast());
    }

    static VideoMessage.Play pushPlay(int id) {
        return new VideoMessage.Play(id, MANIFEST, VideoMessage.TRANSPORT_PUSH, "", 0, "/v/f/1", "", 0, "", 1);
    }

    static VideoMessage.Segment chunk(int id, long index) {
        return new VideoMessage.Segment(id, "s", index, 0, 4000, index + 1, new byte[2000]);
    }

    /** Far beyond the 96-block range: the screen's next visibility decision is to pause. */
    static final net.minecraft.world.phys.Vec3 FAR = new net.minecraft.world.phys.Vec3(10_000, 0, 0);

    @Test
    void anAwakeHttpScreenFallingBackToPushKeepsTheChunksBeforeTheNextFrame() {
        VideoModule m = module(cache, new ArrayList<>(), "127.0.0.1");
        m.receive(quad(1, 0));
        m.receive(new VideoMessage.Play(1, MANIFEST, VideoMessage.TRANSPORT_HTTP, "", 25880, "/v/f/1", "tok", 0, "", 1));
        m.screenOf(1).acceptPush = true; // visible (as a frame decides; waking needs a GPU)
        m.receive(pushPlay(1)); // the fallback: PLAY comes before the chunks on the same connection
        m.receive(chunk(1, 0));
        assertTrue(m.pushBytesHeld() > 0, "kept, not acked and thrown away");
    }

    /** In front of quad(1, 0), a few blocks away: in view and near. */
    static final net.minecraft.world.phys.Vec3 NEAR = new net.minecraft.world.phys.Vec3(0.5, 0.5, 3);

    /** Fills the video budget, as a player still ending holds its reservation: waking fails for want of room. */
    static long fillVideoMemory(VideoModule m) {
        long all = m.videoMemory().capacity() - m.videoMemory().used();
        assertTrue(m.videoMemory().tryReserve(all));
        return all;
    }

    @Test
    void aVisiblePushScreenMovedALittleKeepsWhatItHasAndTakesMore() {
        VideoModule m = module(cache, new ArrayList<>(), "127.0.0.1");
        fillVideoMemory(m); // no GPU here: the screen stays visible but can't wake, which push doesn't care about
        m.receive(quad(1, 0));
        m.receive(pushPlay(1));
        m.screenOf(1).prepare(NEAR, null, 70, 720); // visible
        assertTrue(m.screenOf(1).waitingForMemory && !m.screenOf(1).awake());
        m.receive(chunk(1, 0));
        long held = m.pushBytesHeld();
        assertTrue(held > 0);
        m.receive(quad(1, 0.5)); // moved half a block: a new screen, the same playback
        m.receive(quad(1, 0.25)); // and again before any frame
        assertEquals(held, m.pushBytesHeld(), "nothing dropped: it plays on where it was");
        m.receive(chunk(1, 1));
        assertTrue(m.pushBytesHeld() > held, "and the next segment is taken before the next frame");
        // moved out of range instead: the next visibility decision frees it all
        m.screenOf(1).prepare(FAR, null, 70, 720);
        assertEquals(0, m.pushBytesHeld());
    }

    @Test
    void httpScreensSendNoWant() {
        List<VideoMessage> sent = new ArrayList<>();
        VideoModule m = module(cache, sent, "127.0.0.1");
        m.receive(quad(1, 0));
        m.receive(new VideoMessage.Play(1, MANIFEST, VideoMessage.TRANSPORT_HTTP, "", 25880, "/v/f/1", "tok", 0, "", 1));
        m.receive(quad(2, 5));
        m.receive(pushPlay(2));
        m.screenOf(1).prepare(FAR, null, 70, 720);
        m.screenOf(2).prepare(FAR, null, 70, 720);
        assertEquals(List.of(new VideoMessage.Want(2, "")), sent.stream().filter(x -> x instanceof VideoMessage.Want).toList());
    }

    @Test
    void aReplacementWaitingForTheOldPlayersMemoryKeepsItsPushedSegments() {
        VideoModule m = module(cache, new ArrayList<>(), "127.0.0.1");
        m.receive(quad(1, 0));
        m.receive(new VideoMessage.Play(1, MANIFEST, VideoMessage.TRANSPORT_HTTP, "", 25880, "/v/f/1", "tok", 0, "", 1));
        m.screenOf(1).acceptPush = true; // it was visible and playing
        long old = fillVideoMemory(m); // its player is still ending: its decode memory isn't back yet
        m.receive(pushPlay(1)); // the fallback to push
        m.receive(chunk(1, 0));
        long held = m.pushBytesHeld();
        assertTrue(held > 0);
        for (int i = 0; i < 3; i++) m.screenOf(1).prepare(NEAR, null, 70, 720); // visible, but no room to wake yet
        assertTrue(m.screenOf(1).waitingForMemory);
        assertEquals(held, m.pushBytesHeld(), "kept while it waits: push has its own budget");
        m.videoMemory().release(old); // the old player has ended
        m.screenOf(1).prepare(NEAR, null, 70, 720);
        assertTrue(!m.screenOf(1).waitingForMemory, "it tried to wake (here that fails at the GPU, which a test has none of)");
    }
}
