package com.sneakyav.client.audio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.sneakyav.client.audio.VoiceTesting.play;
import static com.sneakyav.client.audio.VoiceTesting.ramp;
import static com.sneakyav.client.audio.VoiceTesting.sample;
import static com.sneakyav.client.audio.VoiceTesting.until;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        boolean plugged = true;
        /** Takes what it's given and never plays it. */
        boolean mute;
        /** Runs whenever it's given a block. */
        Runnable onQueue = () -> { };

        @Override
        public boolean connected() {
            assertFalse(closed, "used after it was closed");
            return plugged;
        }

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
            float gain = 1f;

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
                onQueue.run();
                blocks.add(block.clone());
            }

            @Override
            public void start(long frame) {
                start = frame;
                startedWith = start < 0 ? 0 : startedWith;
            }

            @Override
            public void gain(float gain) {
                this.gain = gain;
            }

            @Override
            public boolean started() {
                return !mute && start >= 0 && Speaker.frame(around.nanos - 400 * MS) >= start;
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
        around.opener = () -> speaker = new Fake();
        engine.welcomed(connection);
        engine.step();
        assertEquals(List.of("ENGINE true"), sent());
    }

    /** Ends its decoders: they share threads and memory with the other tests'. */
    @AfterEach
    void tearDown() {
        engine.disconnected();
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
        public int ping() {
            return around.ping();
        }

        @Override
        public String device() {
            return around.device();
        }

        @Override
        public Speaker open(String device, AudioType type) {
            return around.open(device, type);
        }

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
    void theMeterHearsNothingOfAVoiceThatNeverStartsAndCannotStopOne() throws Exception {
        around.metering = true;
        prepared(voice(1, 0, 0));
        speaker.onQueue = () -> around.nanos += 100 * MS; // too busy: past the start by the time it's queued
        send(new VoiceOps.Start(1, around.server() + 300 * MS, 0));
        pass(200);
        assertEquals(1, speaker.voices.size(), "it got as far as the speaker");
        assertTrue(around.heard.isEmpty(), around.heard.toString());
        speaker.onQueue = () -> { };
        sent(); // that it was too late

        prepared(voice(2, 0, 0));
        send(new VoiceOps.Start(2, around.server() + 300 * MS, 0));
        pass(200);
        assertTrue(around.heard.isEmpty(), "with the speaker, not playing yet");
        pass(200);
        assertFalse(around.heard.isEmpty(), "its first blocks, once it plays");
        around.meterFails = true;
        pass(600);
        assertFalse(speaker.voices.getLast().closed, "a meter that fails stops nothing");
    }

    @Test
    void aStopBeforeTheStartEndsItUnheard() throws Exception {
        around.metering = true;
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
        assertTrue(around.heard.isEmpty(), "nor does a slider light up for it: " + around.heard);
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

    /** A voice between START and its time, one READY and one being prepared. */
    private Fake midSwitch() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 250 * MS, 50));
        pass(100);
        prepared(voice(2, 0, 0));
        send(voice(3, 0, 0));
        sent();
        return speaker;
    }

    @Test
    void unpluggingTheDeviceMidSwitchEndsEverythingAndOpensItAgain() throws Exception {
        Fake gone = midSwitch();
        gone.plugged = false;
        engine.step();
        assertTrue(gone.closed && gone.voices.getFirst().closed);
        assertEquals(List.of("ENGINE false"), sent().stream().filter(s -> !s.equals("READY 3")).toList());
        send(voice(4, 0, 0), new VoiceOps.Start(1, around.server() + 250 * MS, 50));
        assertEquals(List.of("FAILED 4 " + VoiceOps.NO_ENGINE), sent());
        pass(1100);
        assertEquals(List.of("ENGINE true"), sent(), "the old voices don't come back by themselves");
        assertTrue(gone != speaker);
    }

    @Test
    void anotherDeviceIsFollowedWithinASecond() throws Exception {
        Fake old = midSwitch();
        around.opener = () -> {
            assertTrue(speaker.closed, "never two at once");
            return speaker = new Fake();
        };
        around.device = "Headphones";
        pass(1100);
        assertTrue(old.voices.getFirst().closed);
        assertEquals(List.of("ENGINE false", "ENGINE true"), sent().stream().filter(s -> s.startsWith("ENGINE")).toList());
        around.type = AudioType.REDUCED; // plays in another way, so it's opened anew
        old = speaker;
        pass(1100);
        assertTrue(old.closed && speaker != old);
        assertEquals(List.of("ENGINE false", "ENGINE true"), sent());
        around.device = null; // voice chat is gone
        pass(1100);
        assertEquals(List.of("ENGINE false"), sent());
    }

    @Test
    void theServerIsToldWhichVoicesThereAreEveryTwoSeconds() throws Exception {
        prepared(voice(1, 0, 0));
        prepared(voice(2, 0, 0));
        around.lists.clear();
        pass(4100);
        assertEquals(List.of(List.of(1, 2), List.of(1, 2)), around.lists);
        // it gave up on the server for a while, which never noticed
        engine.disconnected();
        engine.step();
        around.lists.clear();
        engine.welcomed(connection);
        engine.step();
        assertEquals(List.of(List.of()), around.lists, "right after WELCOME");
        speaker.plugged = false;
        engine.step();
        around.opener = () -> {
            throw new IllegalStateException("no sound device");
        };
        around.lists.clear();
        pass(5000);
        assertTrue(around.lists.isEmpty(), "nothing to say while it can't play");
    }

    @Test
    void theRoundTripIsSaidAsSoonAsItsKnown() throws Exception {
        around.ping = -1;
        engine.asked(connection);
        engine.step();
        around.lists.clear();
        pass(500);
        assertTrue(around.lists.isEmpty());
        around.ping = 60;
        pass(500);
        assertEquals(1, around.lists.size());
    }

    @Test
    void voicesEndWhileTheGameStandsStill() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 250 * MS, 0));
        pass(1000);
        Fake.Out out = speaker.voices.getFirst();
        around.ticked = around.nanos;
        pass(3900);
        assertFalse(out.closed);
        pass(200);
        assertTrue(out.closed, "the server goes back to voice chat soon");
        assertFalse(speaker.closed);
        assertEquals(List.of("PLAYING 1"), sent());
        around.ticked = null;
        prepared(voice(2, 0, 0));
    }

    @Test
    void anotherChoiceOfDeviceIsTriedAtOnceWhileTheLastOneKeepsFailing() throws Exception {
        speaker.plugged = false;
        around.opener = () -> {
            throw new IllegalStateException("no sound device");
        };
        pass(70_000);
        sent();
        around.opener = () -> speaker = new Fake();
        around.device = "Headphones";
        pass(1100);
        assertEquals(List.of("ENGINE true"), sent());
    }

    @Test
    void volumesAreReadHoweverTheClockCounts() throws Exception {
        engine.disconnected();
        engine.step();
        around.nanos = Long.MIN_VALUE / 2; // nanoTime may be anything, also below 0
        VoiceEngine early = new VoiceEngine(around);
        early.welcomed(connection);
        early.step();
        sent();
        early.operations(List.of(voice(1, 0, 0)), connection);
        until("READY", () -> {
            early.step();
            return around.sent.contains("READY 1");
        });
        early.operations(List.of(new VoiceOps.Start(1, around.server() + 100 * MS, 0)), connection);
        Runnable second = () -> {
            for (int i = 0; i < 200; i++) {
                around.nanos += 5 * MS;
                early.step();
            }
        };
        second.run();
        around.volume = 0f;
        second.run();
        assertEquals(0f, speaker.voices.getFirst().blocks.getLast()[100]);
        around.device = "Headphones";
        Fake old = speaker;
        second.run();
        assertTrue(old.closed, "nor is the choice of device missed");
        early.disconnected();
        early.step();
    }

    @Test
    void aDeviceThatKeepsFailingIsTriedLessAndLess() throws Exception {
        int[] tries = {0};
        speaker.plugged = false;
        around.opener = () -> {
            tries[0]++;
            speaker = new Fake();
            speaker.plugged = false;
            return speaker;
        };
        pass(60_000);
        assertTrue(tries[0] >= 4 && tries[0] <= 7, tries[0] + " tries in a minute");
    }

    @Test
    void everyWelcomeIsAnsweredAndARepeatChangesNothing() throws Exception {
        around.repeats = true;
        prepared(voice(1, 0, 0));
        engine.asked(connection);
        engine.step();
        assertEquals(List.of("ENGINE true"), sent());
        send(new VoiceOps.Start(1, around.server() + 250 * MS, 50));
        pass(300);
        assertEquals(List.of("PLAYING 1"), sent(), "voices stay");
        around.opener = () -> {
            throw new IllegalStateException("no sound device");
        };
        speaker.plugged = false;
        engine.step();
        sent();
        engine.asked(connection);
        engine.step();
        assertEquals(List.of("ENGINE false"), sent());
        engine.welcomed(new Object());
        engine.step();
        assertEquals(List.of("ENGINE false"), sent(), "and a new session");
        engine.asked(connection);
        engine.step();
        assertTrue(sent().isEmpty(), "not for a connection that's gone");
    }

    private List<VoiceOps.Op> levels(int n) {
        return java.util.Collections.nCopies(n, new VoiceOps.Level(1, 1f, 0));
    }

    @Test
    void aFloodStartsOverInsteadOfPilingUp() throws Exception {
        Fake same = midSwitch();
        for (int i = 0; i < 9; i++) engine.operations(levels(500), connection);
        engine.step();
        assertEquals(List.of("ENGINE false", "ENGINE true"), sent().stream().filter(s -> !s.equals("READY 3")).toList());
        assertTrue(same.voices.getFirst().closed);
        assertFalse(same.closed, "the device is fine");
        prepared(voice(9, 0, 0));
    }

    @Test
    void soundGoesOnWhileMuchIsWaitingAndAResetGoesFirst() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 100 * MS, 0));
        pass(500);
        Fake.Out out = speaker.voices.getFirst();
        engine.operations(levels(VoiceEngine.MAX_WAITING - 1), connection);
        engine.operations(List.of(new VoiceOps.Level(1, 0f, 0)), connection);
        around.nanos += 100 * MS;
        int before = out.blocks.size();
        engine.step();
        assertTrue(out.blocks.size() >= before + 4 && out.blocks.getLast()[0] > 0f, "filled with the last one still waiting");
        engine.operations(List.of(new VoiceOps.Reset(), voice(2, 0, 0)), connection);
        engine.step();
        assertTrue(out.closed);
        until("READY 2, sent after the reset", () -> {
            engine.step();
            return around.sent.contains("READY 2");
        });
    }

    @Test
    void theGameClosingClosesTheDevice() throws Exception {
        engine.begin();
        engine.end();
        assertTrue(speaker.closed);
        assertTrue(sent().isEmpty());
    }

    @Test
    void aStopEndsWhatsQueuedToo() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 100 * MS, 0));
        pass(500);
        Fake.Out out = speaker.voices.getFirst();
        send(new VoiceOps.Stop(1, around.server() + 20 * MS, 50));
        pass(15);
        assertEquals(1f, out.gain);
        pass(30);
        assertEquals(0.5f, out.gain, 0.01f);
        send(new VoiceOps.Stop(1, around.server() + 500 * MS, 0));
        pass(20);
        assertEquals(0.1f, out.gain, 0.01f, "a later one changes nothing");
        pass(5);
        assertTrue(out.closed);

        sent();
        prepared(voice(2, 0, 0));
        send(new VoiceOps.Start(2, around.server() + 100 * MS, 0));
        pass(500);
        send(new VoiceOps.Stop(2, 0, 0));
        assertTrue(speaker.voices.get(1).closed, "at once");
    }

    @Test
    void playingIsOnlySaidOnceItDoes() throws Exception {
        speaker.mute = true;
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 100 * MS, 0));
        pass(550);
        assertTrue(sent().isEmpty());
        pass(100);
        assertEquals(List.of("FAILED 1 " + VoiceOps.OTHER), sent());
        assertTrue(speaker.voices.getFirst().closed);
    }

    @Test
    void aVoiceTheDeviceRefusesFailsAloneAndOneItTakesTooLongOverIsLate() throws Exception {
        prepared(voice(1, 0, 0));
        send(new VoiceOps.Start(1, around.server() + 100 * MS, 0));
        pass(200);
        sent();
        prepared(voice(2, 0, 0));
        prepared(voice(3, 0, 0));
        int[] given = {0};
        speaker.onQueue = () -> {
            if (speaker.voices.size() == 2 && given[0]++ == 0) throw new IllegalStateException("OpenAL error 40963: queue a block");
        };
        send(new VoiceOps.Start(2, around.server() + 100 * MS, 0));
        assertEquals(List.of("FAILED 2 " + VoiceOps.OTHER), sent());
        speaker.onQueue = () -> {
            if (speaker.voices.size() == 3) around.nanos += 20 * MS;
        };
        send(new VoiceOps.Start(3, around.server() + 100 * MS, 0));
        assertEquals(List.of("FAILED 3 " + VoiceOps.LATE), sent());
        assertEquals(-1, speaker.voices.get(2).start);
        assertFalse(speaker.voices.getFirst().closed, "the first plays on");
    }

    @Test
    void aDisconnectMidSwitchEndsVoicesAndAnswersNobody() throws Exception {
        around.repeats = true;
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
        assertTrue(speaker.closed, "no server to play for");
        Object next = new Object();
        engine.welcomed(next);
        engine.step();
        assertEquals(List.of("ENGINE true"), sent());
        engine.operations(List.of(play(3, 0, -1)), connection);
        engine.step();
        assertTrue(sent().isEmpty(), "operations from the server before this one");
    }

    @Test
    void aBrokenDeviceGoesBackToVoiceChat() throws Exception {
        prepared(voice(1, 0, 0));
        Fake broken = speaker;
        broken.fails = true;
        around.opener = () -> {
            throw new IllegalStateException("no scheduled starts in this OpenAL");
        };
        engine.step();
        assertEquals(List.of("ENGINE false"), sent());
        assertTrue(broken.closed);
        pass(1100);
        assertTrue(sent().isEmpty(), "said once");
        around.opener = () -> speaker = new Fake();
        pass(2100);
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
    void aLevelBetweenStartAndTheSwitchHasFadedUntilItComesIn() throws Exception {
        VoiceOps.Play play = voice(1, 0, 0);
        prepared(play);
        long at = around.server() + 300 * MS;
        send(new VoiceOps.Start(1, at, 0));
        send(new VoiceOps.Level(1, 0f, 500));
        pass(800);
        assertRamp(play, at, 300, 1f, 500);
    }

    @Test
    void aSecondLevelBeforeTheSwitchGoesOnFromWhereTheFirstGotTo() throws Exception {
        VoiceOps.Play play = voice(1, 0, 0);
        prepared(play);
        long at = around.server() + 500 * MS;
        send(new VoiceOps.Start(1, at, 0));
        send(new VoiceOps.Level(1, 0f, 400));
        pass(100);
        send(new VoiceOps.Level(1, 0f, 1000)); // from three quarters
        pass(1000);
        assertRamp(play, at, 400, 0.75f, 1000);
    }

    @Test
    void aLevelWhileTheSpeakerWaitsForTheStartIsDownInTime() throws Exception {
        VoiceOps.Play play = voice(1, 0, 0);
        prepared(play);
        long at = around.server() + 190 * MS;
        send(new VoiceOps.Start(1, at, 0));
        pass(40);
        assertEquals(1, speaker.voices.size(), "handed over");
        send(new VoiceOps.Level(1, 0f, 500)); // 150 ms before it's heard
        pass(900);
        List<float[]> blocks = speaker.voices.getFirst().blocks;
        int queued = 6; // went to the speaker before it came
        assertTrue(blocks.get(queued)[0] > 0);
        float[] last = blocks.get(queued + (500 - 150) / 20 + 1);
        for (float sample : last) assertEquals(0f, sample);
    }

    /** The voice comes in {@code before} ms into a ramp from {@code from} to nothing, at the sample the timeline says. */
    private void assertRamp(VoiceOps.Play play, long at, int before, float from, int millis) {
        List<float[]> blocks = speaker.voices.getFirst().blocks;
        long first = (at - play.anchorNanos()) * 48 / 1_000_000;
        int checked = 0;
        for (int i = 0; i < 25; i++) {
            float full = (first + i * 960L) % 20_011 + 1;
            if (full < 2000) continue; // too quiet to tell, or just where the test's signal starts over
            float level = Math.max(0f, from * (1 - (before + i * 20) / (float) millis));
            assertEquals(level, blocks.get(i)[0] * 32768f / full, 0.02f, "block " + i);
            checked++;
        }
        assertTrue(checked > 15);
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
    void anEntityIsHeardWhereItLastWasAndNotAtAllBeforeItsSeen() throws Exception {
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
        pass(1000); // not loaded any more: no word of it
        assertEquals(12, out.at[0], 0.01, "where it last was");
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

    @Test
    void aVoiceOnTheListenersOwnHeadHasNoDirection() throws Exception {
        VoiceOps.Play p = voice(1, 0, 0);
        VoiceOps.Place on = new VoiceOps.Place(VoiceOps.Place.Kind.ENTITY, 0, 0, 0, 12, 48f);
        prepared(new VoiceOps.Play(1, p.hash(), p.anchorNanos(), 0, p.length(), 0, p.rate(), 1f, "music", 1f, on));
        engine.entityAt(12, new double[] {3, 0, 0});
        send(new VoiceOps.Start(1, around.server() + 100 * MS, 0));
        pass(200);
        Fake.Out out = speaker.voices.getFirst();
        assertEquals(3, out.at[0]);
        around.listening = 12; // as when a spectator goes into them
        pass(50);
        assertNull(out.at);
    }
}
