package com.sneakyav.client.voice;

import com.sneakyav.client.api.VoiceAddon;
import com.sneakyav.protocol.VoicePacket;
import org.concentus.OpusDecoder;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MicrophoneTest {
    private final List<VoicePacket.Mic> sent = new ArrayList<>();
    private final MicChain chain = new MicChain(sent::add);

    /** A 220 Hz tone at {@code db}, going on from frame {@code n}. */
    private static short[] tone(float db, int n) {
        short[] f = new short[VoicePacket.FRAME_SAMPLES];
        double size = Level.factor(db) * 32767 * Math.sqrt(2);
        for (int i = 0; i < f.length; i++) f[i] = (short) Math.clamp(size * Math.sin(2 * Math.PI * 220 * (n * 960L + i) / 48_000), -32768, 32767);
        return f;
    }

    private static short[] silence() {
        return new short[VoicePacket.FRAME_SAMPLES];
    }

    @Test
    void levelsAreInDb() {
        assertEquals(-20, Level.of(tone(-20, 0)), 0.3);
        assertEquals(-17, Level.peak(tone(-20, 0)), 0.3);
        assertEquals(Level.SILENT, Level.of(silence()));
    }

    @Test
    void byVoiceItStartsAFrameEarlyAndEndsAWhileAfter() {
        for (int i = 0; i < 10; i++) chain.frame(silence(), null, -45, VoicePacket.NORMAL);
        assertTrue(sent.isEmpty());
        chain.frame(tone(-20, 0), null, -45, VoicePacket.WHISPER);
        assertEquals(2, sent.size(), "with the frame before it");
        for (int i = 0; i < 100; i++) chain.frame(silence(), null, -45, VoicePacket.NORMAL);
        assertEquals(2 + MicChain.HANG_FRAMES + 1, sent.size());
        assertEquals(0, sent.getLast().opus().length);
        assertFalse(chain.talking());
        for (int i = 0; i < sent.size(); i++) assertEquals(i, sent.get(i).seq());
        assertEquals(VoicePacket.WHISPER, sent.getFirst().mode());
    }

    @Test
    void theGateIsOpenOnlyWhileTheKeyIsHeldOrTheVoiceIsLoudEnough() {
        MicChain.Gate gate = new MicChain.Gate();
        assertFalse(gate.open(tone(-10, 0), false, -45), "loud, but the key isn't held");
        assertTrue(gate.open(silence(), true, -45));
        assertFalse(gate.open(silence(), false, -45));
        assertFalse(gate.open(silence(), null, -45));
        assertTrue(gate.open(tone(-20, 0), null, -45));
        for (int i = 0; i < MicChain.HANG_FRAMES; i++) assertTrue(gate.open(silence(), null, -45));
        assertFalse(gate.open(silence(), null, -45));
        gate.open(tone(-20, 0), null, -45);
        gate.close();
        assertFalse(gate.open(silence(), null, -45));
    }

    @Test
    void byKeyItSendsExactlyWhileHeld() {
        chain.frame(tone(-10, 0), false, -45, VoicePacket.NORMAL);
        assertTrue(sent.isEmpty(), "loud, but the key isn't held");
        chain.frame(silence(), true, -45, VoicePacket.SHOUT);
        chain.frame(silence(), true, -45, VoicePacket.SHOUT);
        chain.frame(silence(), false, -45, VoicePacket.NORMAL);
        chain.frame(silence(), false, -45, VoicePacket.NORMAL);
        assertEquals(3, sent.size());
        assertEquals(VoicePacket.SHOUT, sent.getLast().mode());
    }

    @Test
    void changingToAKeyWhileTalkingEndsItAtOnce() {
        chain.frame(tone(-20, 0), null, -45, VoicePacket.NORMAL);
        chain.frame(tone(-20, 1), false, -45, VoicePacket.NORMAL);
        assertEquals(0, sent.getLast().opus().length);
        assertFalse(chain.talking());
    }

    /** The same words sound and weigh the same whatever was said before the pause. */
    @Test
    void aTalkHasNothingOfTheOneBefore() {
        for (int i = 0; i < 20; i++) chain.frame(tone(-20, i), true, 0, VoicePacket.NORMAL);
        List<VoicePacket.Mic> first = List.copyOf(sent);
        chain.silence();
        for (int i = 0; i < 20; i++) chain.frame(tone(-6, i * 3), true, 0, VoicePacket.NORMAL);
        chain.silence();
        sent.clear();
        for (int i = 0; i < 20; i++) chain.frame(tone(-20, i), true, 0, VoicePacket.NORMAL);
        for (int i = 0; i < 20; i++) assertArrayEquals(first.get(i).opus(), sent.get(i).opus());
    }

    @Test
    void whatIsSentSoundsTheSameAndFits() throws Exception {
        for (int i = 0; i < 50; i++) chain.frame(tone(-20, i), true, 0, VoicePacket.NORMAL);
        OpusDecoder decoder = new OpusDecoder(48_000, 1);
        short[] pcm = new short[VoicePacket.FRAME_SAMPLES];
        for (VoicePacket.Mic m : sent) {
            assertTrue(m.opus().length <= VoicePacket.MAX_OPUS);
            decoder.decode(m.opus(), 0, m.opus().length, pcm, 0, pcm.length, false);
        }
        assertEquals(-20, Level.of(pcm), 1.5);
    }

    @Test
    void turningItUpNeverCutsHard() {
        short[] f = tone(-6, 0);
        MicChain.amplify(f, 24);
        for (short s : f) assertTrue(Math.abs((int) s) <= 32767 && s != Short.MIN_VALUE);
        short[] same = tone(-20, 0);
        MicChain.amplify(same, 0);
        assertArrayEquals(tone(-20, 0), same);
        MicChain.amplify(same, 6);
        assertEquals(-14, Level.of(same), 0.3);
    }

    @Test
    void theTestSaysWhatIsWrong() {
        assertEquals(MicTest.Verdict.NOTHING, MicTest.judge(Collections.nCopies(250, silence())));
        assertEquals(MicTest.Verdict.QUIET, MicTest.judge(Collections.nCopies(250, tone(-40, 0))));
        assertEquals(MicTest.Verdict.LOUD, MicTest.judge(Collections.nCopies(250, tone(-1, 0))));
        List<short[]> speech = new ArrayList<>(Collections.nCopies(150, silence())); // with pauses
        speech.addAll(Collections.nCopies(100, tone(-20, 0)));
        assertEquals(MicTest.Verdict.GOOD, MicTest.judge(speech));
    }

    @Test
    void theTestRecordsOnceAndKeepsNothing() {
        MicTest test = new MicTest();
        assertNull(test.record(silence()));
        test.start();
        for (int i = 1; i < MicTest.FRAMES; i++) assertNull(test.record(tone(-20, i)));
        List<short[]> all = test.record(tone(-20, 0));
        assertEquals(MicTest.FRAMES, all.size());
        assertEquals(MicTest.State.PLAYING, test.state());
        assertNull(test.record(silence()));
        test.played();
        assertEquals(MicTest.State.OFF, test.state());
        test.start();
        test.stop();
        test.played();
        assertEquals(MicTest.State.OFF, test.state());
        assertNull(test.verdict());
    }

    @Test
    void settingsComeBackAndNonsenseDoesnt(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        VoiceSettings a = new VoiceSettings(dir.resolve("config/v.properties"));
        a.load();
        a.microphone = "Mic \u00fc = 1";
        a.pushToTalk = true;
        a.micVolume = 6;
        a.servers = java.util.Set.of("play.example.net", "127.0.0.1:25565");
        java.util.UUID loud = new java.util.UUID(1, 2), normal = new java.util.UUID(3, 4);
        a.volumeOf(loud, 9);
        a.volumeOf(normal, 0);
        a.volumeOf(normal, 1);
        a.suppressNoise = false;
        a.save();
        assertFalse(java.nio.file.Files.readString(dir.resolve("config/v.properties")).contains(normal.toString()));
        VoiceSettings b = new VoiceSettings(dir.resolve("config/v.properties"));
        b.load();
        assertEquals(a.microphone, b.microphone);
        assertTrue(b.pushToTalk);
        assertEquals(a.servers, b.servers);
        assertEquals(6, b.micVolume);
        assertEquals(VoiceSettings.LOUDEST, b.volumeOf(loud));
        assertEquals(1, b.volumeOf(normal));
        assertFalse(b.suppressNoise);
        java.nio.file.Files.writeString(dir.resolve("config/v.properties"), "microphone-volume-db=900\nthreshold-db=x\nvoices-volume=NaN\nplayer-volume.x=2\nplayer-volume." + loud + "=NaN\n");
        VoiceSettings c = new VoiceSettings(dir.resolve("config/v.properties"));
        c.load();
        assertEquals(0, c.micVolume);
        assertEquals(-45, c.threshold);
        assertEquals(1, c.volume);
        assertEquals(1, c.volumeOf(loud));
        assertTrue(c.suppressNoise);
        java.nio.file.Files.writeString(dir.resolve("config/v.properties"), "player-volume." + loud + "=3.5\n");
        c.load();
        assertEquals(2, c.volumeOf(loud), "from when it went to 400%");
    }

    @Test
    void anAddonDecidesWhoseAFrameIs() {
        List<String> told = new ArrayList<>();
        VoiceAddon.Whose[] whose = {VoiceAddon.Whose.OTHER};
        MicChain chain = new MicChain(sent::add, () -> new VoiceAddon() {
            @Override
            public Whose frame(boolean ownKey, int tail) {
                told.add(ownKey + " " + tail);
                return whose[0];
            }

            @Override
            public byte[] encoded(byte[] opus) {
                byte[] marked = new byte[opus.length + 1];
                marked[0] = 4;
                System.arraycopy(opus, 0, marked, 1, opus.length);
                return marked;
            }

            @Override
            public void ended() {
                told.add("ended");
            }

            @Override
            public void silence() {
                told.add("silence");
            }
        });
        chain.frame(tone(-20, 0), true, false, 15, -45, VoicePacket.NORMAL);
        assertEquals(4, sent.getLast().opus()[0], "marked");
        whose[0] = VoiceAddon.Whose.OWN;
        chain.frame(tone(-20, 1), true, true, 15, -45, VoicePacket.NORMAL);
        assertEquals(0, sent.getLast().opus()[0] & 4, "one's own never looks marked");
        whose[0] = VoiceAddon.Whose.NOBODY;
        chain.frame(tone(-20, 2), true, false, 15, -45, VoicePacket.NORMAL);
        chain.frame(tone(-20, 3), true, false, 15, -45, VoicePacket.NORMAL);
        assertEquals(List.of(0, 1, 2), sent.stream().map(VoicePacket.Mic::seq).toList(), "kept back but for one end");
        assertEquals(0, sent.getLast().opus().length);
        chain.frame(tone(-20, 4), false, false, 15, -45, VoicePacket.NORMAL);
        assertEquals(List.of("false 15", "true 15", "false 15", "ended", "false 15", "silence"), told);
    }

    @Test
    void aKeyPressedWhileTypingIsALetterButOneHeldGoesOn() {
        assertTrue(HeldKey.held(false, true, false));
        assertFalse(HeldKey.held(false, true, true));
        assertTrue(HeldKey.held(true, true, true));
        assertFalse(HeldKey.held(true, false, false));
    }
}
