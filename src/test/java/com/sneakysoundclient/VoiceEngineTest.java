package com.sneakysoundclient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.sneakysoundclient.VoiceTesting.play;
import static com.sneakysoundclient.VoiceTesting.ramp;
import static com.sneakysoundclient.VoiceTesting.sample;
import static com.sneakysoundclient.VoiceTesting.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The rules of "Voices" in the protocol, on a clock the test moves. */
@Timeout(30)
class VoiceEngineTest {

    private static final long MS = 1_000_000L;
    @TempDir Path dir;
    private final VoiceTesting.Around around = new VoiceTesting.Around();
    private final VoiceEngine engine = new VoiceEngine(around);
    private final Object connection = new Object();
    private Fake speaker;

    /** Plays by the clock: keeps what each voice gave it, and when. */
    private final class Fake implements Speaker {
        final List<Out> voices = new ArrayList<>();
        int room = 100;
        boolean closed;
        boolean fails;
        /** Goes forward this much at a time, as real ones do. */
        long period = 1;
        long wobble;

        @Override
        public long nanos() {
            if (fails) throw new IllegalStateException("the device is gone");
            assertFalse(closed, "used after it was closed");
            long now = around.nanos - 400 * MS; // its own clock
            return now - now % period + period / 2 + (long) (wobble * Math.sin(now / 240e6));
        }

        @Override
        public void listener(float[] pose) {
        }

        @Override
        public Voice open() {
            if (voices.size() >= room) return null;
            Out out = new Out();
            voices.add(out);
            return out;
        }

        @Override
        public void close() {
            closed = true;
        }

        final class Out implements Voice {
            final List<float[]> blocks = new ArrayList<>();
            long start = -1;
            int startedWith;
            boolean closed;
            double[] at;

            private long played() {
                return start < 0 ? 0 : Math.max(0, (Speaker.frame(around.nanos - 400 * MS) - start) / VoiceTrack.BLOCK);
            }

            @Override
            public void flat() {
                at = null;
            }

            @Override
            public void at(double x, double y, double z, float range) {
                at = new double[] {x, y, z};
            }

            @Override
            public int room() {
                return (int) (6 - Math.max(0, blocks.size() - startedWith - played()));
            }

            @Override
            public void queue(float[] block) {
                blocks.add(block.clone());
            }

            @Override
            public void start(long frame) {
                start = frame;
                startedWith = start < 0 ? 0 : startedWith;
            }

            @Override
            public boolean dry() {
                return played() >= blocks.size() - startedWith;
            }

            @Override
            public void close() {
                closed = true;
            }
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        around.file = ramp(dir, 600_000);
        engine.welcomed(connection);
        open();
        around.sent.clear();
    }

    private void open() {
        engine.deviceOpened(() -> speaker = new Fake());
        engine.step();
    }

    private void send(VoiceOps.Op... ops) {
        engine.operations(List.of(ops), connection);
        engine.step();
    }

    /** The clock moves on, about 50 times as fast as a real one: slow enough for the decoding threads. */
    private void pass(long millis) throws InterruptedException {
        for (long i = 0; i < millis; i += 5) {
            if (i % 50 == 0) Thread.sleep(1);
            around.nanos += 5 * MS;
            engine.step();
        }
    }

    private List<String> sent() {
        List<String> now = List.copyOf(around.sent);
        around.sent.clear();
        return now;
    }

    /** A voice whose timeline started {@code ago} ms back. */
    private VoiceOps.Play voice(int id, long ago, int loopFrom) {
        VoiceOps.Play p = play(id, 600_000, loopFrom);
        return new VoiceOps.Play(id, p.hash(), around.server() - ago * MS, 0, p.length(), loopFrom, p.rate(), 1f, "music", 1f, p.place());
    }

    private void prepared(VoiceOps.Play play) throws Exception {
        send(play);
        until("READY " + play.voice(), () -> {
            engine.step();
            return around.sent.contains("READY " + play.voice());
        });
        assertEquals(List.of("READY " + play.voice()), sent());
    }

    @Test
    void preparesSilentlyThenStartsOnTimeAtTheRightPlace() throws Exception {
        prepared(voice(1, 2000, 0));
        pass(300);
        assertTrue(speaker.voices.isEmpty(), "nothing until START");
        long at = around.server() + 250 * MS;
        send(new VoiceOps.Start(1, at, 0));
        pass(245);
        assertTrue(sent().isEmpty(), "not playing yet");
        pass(10);
        assertEquals(List.of("PLAYING 1"), sent());
        Fake.Out out = speaker.voices.getFirst();
        assertEquals(Speaker.frame(at - VoiceTesting.Around.OFFSET - 400 * MS), out.start);
        // 2000 + 300 + 250 ms into the timeline
        assertEquals(sample(2550 * 48), out.blocks.getFirst()[0] * 32768f, 1f);
        pass(1000);
        assertEquals(sample(2550 * 48 + 10 * VoiceTrack.BLOCK), out.blocks.get(10)[0] * 32768f, 1f);
        assertTrue(sent().isEmpty());
    }

    @Test
    void aLateStartFailsAndLetsGo() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 5 * MS, 50));
        assertEquals(List.of("FAILED 1 " + VoiceOps.LATE), sent());
        assertTrue(speaker.voices.isEmpty());
        send(new VoiceOps.Start(1, around.server() + 500 * MS, 50), new VoiceOps.Level(1, 0f, 0), new VoiceOps.Stop(1, 0, 0));
        pass(600);
        assertTrue(sent().isEmpty(), "what's still on its way for it is ignored");
    }

    @Test
    void aStartBeforeItsReadyCountsIfItsReadyInTime() throws Exception {
        VoiceOps.Play play = voice(1, 0, 0);
        send(play, new VoiceOps.Start(1, around.server() + 1000 * MS, 50));
        until("READY", () -> {
            engine.step();
            return around.sent.contains("READY 1");
        });
        pass(1005);
        assertEquals(List.of("READY 1", "PLAYING 1"), sent());

        around.file = null; // will never be ready
        VoiceEngine slow = new VoiceEngine(new Never(around));
        slow.welcomed(connection);
        slow.deviceOpened(() -> speaker = new Fake());
        slow.step();
        sent();
        slow.operations(List.of(voice(2, 0, 0), new VoiceOps.Start(2, around.server() + 300 * MS, 50)), connection);
        for (int i = 0; i < 100; i++) {
            around.nanos += 5 * MS;
            slow.step();
        }
        assertEquals(List.of("FAILED 2 " + VoiceOps.LATE), sent());
        Never.release.countDown();
    }

    /** Files that take for ever to open. */
    private record Never(VoiceTesting.Around around) implements VoiceEngine.Surroundings {
        static final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);

        @Override
        public Long serverOffset() {
            return around.serverOffset();
        }

        @Override
        public float volume(String slider) {
            return 1f;
        }

        @Override
        public float[] listener() {
            return around.listener();
        }

        @Override
        public ClipStream.Source file(String hash) {
            return new ClipStream.Source() {
                @Override
                public Path open() {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public void send(Object connection, byte[] message) {
            around.send(connection, message);
        }

        @Override
        public long nanoTime() {
            return around.nanoTime();
        }
    }

    @Test
    void aStopBeforeTheStartEndsItUnheard() throws Exception {
        prepared(voice(1, 0, 0));
        long at = around.server() + 300 * MS;
        send(new VoiceOps.Start(1, at, 0));
        pass(100);
        send(new VoiceOps.Stop(1, at - 10 * MS, 0));
        assertTrue(speaker.voices.getFirst().closed, "its first blocks were queued already");
        pass(500);
        assertTrue(sent().isEmpty(), "never PLAYING");

        // not with the speaker yet
        prepared(voice(2, 0, 0));
        send(new VoiceOps.Start(2, around.server() + 600 * MS, 0));
        send(new VoiceOps.Stop(2, around.server() + 500 * MS, 0));
        pass(1000);
        assertTrue(sent().isEmpty());
        assertEquals(1, speaker.voices.size());
    }

    @Test
    void aSeekIsANewVoiceWhoseStartMeetsTheOldOnesStop() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 250 * MS, 0));
        pass(500);
        sent();
        prepared(voice(2, 5000, 0));
        long at = around.server() + 300 * MS;
        send(new VoiceOps.Start(2, at, 100), new VoiceOps.Stop(1, at, 100));
        pass(700);
        assertEquals(List.of("PLAYING 2"), sent());
        Fake.Out old = speaker.voices.get(0);
        Fake.Out now = speaker.voices.get(1);
        assertTrue(old.closed);
        assertFalse(now.closed);
        // over the 100 ms both fades add up to one
        long meet = now.start;
        for (int ms = 0; ms < 100; ms += 10) {
            long frame = meet + ms * 48;
            float o = old.blocks.get((int) ((frame - old.start) / 960))[(int) ((frame - old.start) % 960)] * 32768f;
            float n = now.blocks.get(ms * 48 / 960)[ms * 48 % 960] * 32768f;
            float gainOld = o / sample((500 - 250 + 300) * 48 + (frame - meet) + 250 * 48);
            assertEquals(ms / 100f, n / sample((5000 + 300) * 48 + ms * 48), 0.01, "new at " + ms);
            assertTrue(gainOld <= 1.01f);
        }
    }

    @Test
    void theDeviceGoingAwayMidSwitchEndsEverythingWithOneEngineMessage() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 250 * MS, 50)); // between START and its time
        pass(100);
        prepared(voice(2, 0, 0)); // READY, no START yet
        send(voice(3, 0, 0)); // being prepared
        sent();
        Fake gone = speaker;
        engine.begin(); // its own thread, as in the game, so the wait is real
        engine.deviceClosing();
        assertTrue(gone.closed);
        assertTrue(gone.voices.getFirst().closed);
        assertEquals(List.of("ENGINE false"), sent().stream().filter(s -> !s.equals("READY 3")).toList());
        engine.operations(List.of(voice(4, 0, 0), new VoiceOps.Start(1, around.server() + 250 * MS, 50)), connection);
        until("an answer", () -> !around.sent.isEmpty());
        assertEquals(List.of("FAILED 4 " + VoiceOps.NO_ENGINE), sent());
        engine.deviceOpened(() -> speaker = new Fake());
        until("ready again", () -> around.sent.contains("ENGINE true"));
        assertEquals(List.of("ENGINE true"), sent(), "the old voices don't come back by themselves");
    }

    @Test
    void aDisconnectMidSwitchEndsVoicesAndAnswersNobody() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 250 * MS, 50));
        pass(100);
        engine.disconnected();
        pass(300);
        assertTrue(sent().isEmpty());
        assertTrue(speaker.voices.getFirst().closed);
        engine.operations(List.of(voice(2, 0, 0)), connection);
        pass(50);
        assertTrue(sent().isEmpty(), "operations from a connection that's gone");
        Object next = new Object();
        engine.welcomed(next);
        engine.step();
        assertEquals(List.of("ENGINE true"), sent());
        engine.operations(List.of(play(3, 0, -1)), connection);
        engine.step();
        assertTrue(sent().isEmpty(), "operations from the server before this one");
    }

    @Test
    void aStuckEngineDoesntHoldMinecraftUpAndIsDoneForGood() throws Exception {
        engine.begin();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Fake stuck = speaker;
        engine.deviceOpened(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return stuck;
        });
        long from = System.nanoTime();
        engine.deviceClosing();
        long took = (System.nanoTime() - from) / MS;
        assertTrue(took < VoiceEngine.CLOSE_MILLIS + 500, took + " ms");
        assertEquals("ENGINE false", around.sent.getLast());
        sent();
        release.countDown();
        engine.deviceOpened(Fake::new);
        engine.welcomed(new Object());
        Thread.sleep(200);
        assertTrue(sent().isEmpty(), "never ready again");
    }

    @Test
    void aBrokenDeviceGoesBackToVoiceChat() throws Exception {
        prepared(voice(1, 0, 0));
        Fake broken = speaker;
        broken.fails = true;
        engine.step();
        assertEquals(List.of("ENGINE false"), sent());
        assertTrue(broken.closed);
        engine.deviceOpened(() -> {
            throw new IllegalStateException("no scheduled starts in this OpenAL");
        });
        engine.step();
        assertEquals(List.of("ENGINE false"), sent());
        open();
        assertEquals(List.of("ENGINE true"), sent());
    }

    @Test
    void failuresSayWhy() throws Exception {
        around.file = null;
        send(voice(1, 0, 0));
        until("no file", () -> {
            engine.step();
            return !around.sent.isEmpty();
        });
        assertEquals(List.of("FAILED 1 " + VoiceOps.NO_FILE), sent());
        around.file = java.nio.file.Files.writeString(dir.resolve("text"), "not audio at all");
        send(voice(2, 0, 0));
        until("not audio", () -> {
            engine.step();
            return !around.sent.isEmpty();
        });
        assertEquals(List.of("FAILED 2 " + VoiceOps.UNPLAYABLE), sent());
        send(play(3, 0, -1));
        assertEquals(List.of("FAILED 3 " + VoiceOps.OTHER), sent());

        around.file = ramp(dir, 600_000);
        speaker.room = 0;
        prepared(voice(4, 0, 0));
        send(new VoiceOps.Start(4, around.server() + 100 * MS, 0));
        assertEquals(List.of("FAILED 4 " + VoiceOps.FULL), sent());
        for (int i = 10; i < 10 + VoiceEngine.MAX_VOICES; i++) send(voice(i, 0, 0));
        send(voice(99, 0, 0));
        assertTrue(sent().contains("FAILED 99 " + VoiceOps.FULL));
        send(new VoiceOps.Reset());
        prepared(voice(100, 0, 0));
    }

    @Test
    void aVoiceThatPlaysOnceEndsByItself() throws Exception {
        prepared(voice(1, 12_000, -1)); // the last half second
        send(new VoiceOps.Start(1, around.server() + 100 * MS, 0));
        pass(700);
        assertEquals(List.of("PLAYING 1"), sent());
        assertTrue(speaker.voices.getFirst().closed);
    }

    @Test
    void aDeviceClockThatGoesInStepsDoesntSetOffCorrections() throws Exception {
        speaker.period = 21_333_333;
        speaker.wobble = 6 * MS;
        pass(500);
        prepared(voice(1, 0, 0));
        long at = around.server() + 250 * MS;
        send(new VoiceOps.Start(1, at, 0));
        pass(8000);
        Fake.Out out = speaker.voices.getFirst();
        float first = out.blocks.getFirst()[0] * 32768f;
        for (int i = 0; i < out.blocks.size(); i++) {
            assertEquals((first - 1 + i * 960) % 20_011 + 1, out.blocks.get(i)[0] * 32768f, 1f, "block " + i + " follows the one before to the sample");
        }
    }

    @Test
    void aLevelBetweenStartAndTheSwitchFadesFromFull() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 250 * MS, 0));
        send(new VoiceOps.Level(1, 0f, 1000));
        pass(800);
        List<float[]> blocks = speaker.voices.getFirst().blocks;
        float first = blocks.getFirst()[0] * 32768f;
        for (int i : new int[] {10, 20}) {
            float full = (first - 1 + i * 960) % 20_011 + 1;
            assertEquals(full * (1 - i / 50f), blocks.get(i)[0] * 32768f, full * 0.01f, "block " + i);
        }
    }

    @Test
    void aStallGoesOnWhereTheTimelineIsByThen() throws Exception {
        prepared(voice(1, 0, 0));
        long at = around.server() + 100 * MS;
        send(new VoiceOps.Start(1, at, 0));
        pass(200);
        Fake.Out out = speaker.voices.getFirst();
        long before = out.start;
        around.nanos += 1000 * MS; // the whole computer stood still
        engine.step();
        assertTrue(out.start > before, "started again");
        // what plays now is what the timeline says for that moment
        long late = out.start - before;
        int resumed = out.blocks.size() - 6;
        until("decoded on", () -> {
            around.nanos += 5 * MS;
            engine.step();
            float[] last = out.blocks.getLast();
            return last[0] != 0f;
        });
        long frame = out.start + (long) (out.blocks.size() - 1 - resumed) * 960;
        assertEquals(sample(100 * 48 + frame - before), out.blocks.getLast()[0] * 32768f, 1f, "late by " + late);
    }

    @Test
    void anEntityIsHeardWhereItIsAndNotAtAllWhileItsUnknown() throws Exception {
        VoiceOps.Play p = voice(1, 0, 0);
        VoiceOps.Place on = new VoiceOps.Place(VoiceOps.Place.Kind.ENTITY, 0, 0, 0, 12, 48f);
        prepared(new VoiceOps.Play(1, p.hash(), p.anchorNanos(), 0, p.length(), 0, p.rate(), 1f, "music", 1f, on));
        assertEquals(java.util.Set.of(12), engine.watched());
        send(new VoiceOps.Start(1, around.server() + 100 * MS, 0));
        pass(200);
        Fake.Out out = speaker.voices.getFirst();
        assertEquals(0f, out.blocks.getLast()[0]);
        engine.entityAt(12, new double[] {10, 64, 10});
        pass(50);
        engine.entityAt(12, new double[] {12, 64, 10});
        pass(25);
        assertEquals(11, out.at[0], 0.01, "half way between two ticks");
        assertTrue(out.blocks.getLast()[0] > 0f);
        send(new VoiceOps.Move(1, VoiceOps.Place.FLAT));
        assertTrue(engine.watched().isEmpty());
    }

    @Test
    void theVolumeIsThePlayersSlider() throws Exception {
        around.volume = 0.25f;
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 100 * MS, 0));
        assertEquals(sample(100 * 48 + 7) * 0.25f, speaker.voices.getFirst().blocks.getFirst()[7] * 32768f, 1f);
        around.volume = 0f; // voice chat off
        pass(400);
        assertEquals(0f, speaker.voices.getFirst().blocks.getLast()[7]);
    }

    @Test
    void nothingIsReadyBeforeTheClockIsKnown() throws Exception {
        around.synced = false;
        send(voice(1, 0, 0));
        Thread.sleep(50);
        pass(100);
        assertTrue(sent().isEmpty());
        around.synced = true;
        until("READY", () -> {
            engine.step();
            return around.sent.contains("READY 1");
        });
    }
}
