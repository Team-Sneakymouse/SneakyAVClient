package com.sneakysoundclient;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VoiceOpsTest {

    private static List<VoiceOps.Op> read(SneakySoundClient.Writer writer) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        writer.write(new DataOutputStream(bytes));
        return VoiceOps.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
    }

    /** The same bytes as SneakySendSound's MessagesTest, "VOICES layout matches the spec". */
    private static void play(DataOutputStream out) throws IOException {
        out.writeByte(0);
        out.writeInt(7);
        for (int i = 0; i < 32; i++) out.writeByte(0x0f);
        out.writeLong(99L);
        out.writeInt(48_000);
        out.writeInt(96_000);
        out.writeInt(960);
        out.writeInt(72_000);
        out.writeFloat(0.25f);
        out.writeUTF("music_plots");
        out.writeFloat(0.5f);
        out.writeByte(1);
        out.writeInt(48);
        out.writeInt(-2048);
        out.writeInt(32_008);
        out.writeFloat(24f);
    }

    private static final VoiceOps.Play PLAY = new VoiceOps.Play(7, "0f".repeat(32), 99L, 48_000, 96_000, 960, 72_000, 0.25f,
            "music_plots", 0.5f, new VoiceOps.Place(VoiceOps.Place.Kind.POINT, 1.5, -64, 1000.25, 0, 24f));

    @Test
    void readsWhatTheServerWrites() throws IOException {
        assertEquals(List.of(PLAY, new VoiceOps.Start(7, 5L, 250), new VoiceOps.Stop(8, -5L, 0), new VoiceOps.Level(7, 0.5f, 250),
                new VoiceOps.Move(9, new VoiceOps.Place(VoiceOps.Place.Kind.ENTITY, 0, 0, 0, 12, 48f)), new VoiceOps.Move(9, VoiceOps.Place.FLAT),
                new VoiceOps.Reset()), read(out -> {
                    out.writeShort(7);
                    play(out);
                    out.writeByte(1);
                    out.writeInt(7);
                    out.writeLong(5L);
                    out.writeInt(250);
                    out.writeByte(2);
                    out.writeInt(8);
                    out.writeLong(-5L);
                    out.writeInt(0);
                    out.writeByte(3);
                    out.writeInt(7);
                    out.writeFloat(0.5f);
                    out.writeInt(250);
                    out.writeByte(4);
                    out.writeInt(9);
                    out.writeByte(2);
                    out.writeInt(12);
                    out.writeFloat(48f);
                    out.writeByte(4);
                    out.writeInt(9);
                    out.writeByte(0);
                    out.writeByte(5);
                }));
    }

    @Test
    void stopsAtAnUnknownOperationAndRefusesABrokenMessage() throws IOException {
        assertEquals(List.of(new VoiceOps.Reset()), read(out -> {
            out.writeShort(3);
            out.writeByte(5);
            out.writeByte(99);
            out.writeInt(1);
        }));
        assertThrows(IOException.class, () -> read(out -> out.writeShort(VoiceOps.MAX_OPS + 1)));
        assertThrows(IOException.class, () -> read(out -> {
            out.writeShort(2);
            play(out);
        }));
    }

    @Test
    void numbersThatMakeNoSenseArentPlayed() {
        assertTrue(PLAY.valid());
        VoiceOps.Place point = PLAY.place();
        for (VoiceOps.Play bad : List.of(
                with(0, -1, 48_000, 1f, 1f, point), with(VoiceOps.MAX_LENGTH + 1, -1, 48_000, 1f, 1f, point), with(960, 960, 48_000, 1f, 1f, point),
                with(960, -2, 48_000, 1f, 1f, point), with(960, -1, 22_999, 1f, 1f, point), with(960, -1, 100_001, 1f, 1f, point),
                with(960, -1, 48_000, Float.NaN, 1f, point), with(960, -1, 48_000, -1f, 1f, point), with(960, -1, 48_000, 1f, 1.5f, point),
                with(960, -1, 48_000, 1f, Float.NaN, point), with(960, -1, 48_000, Float.POSITIVE_INFINITY, 1f, point),
                with(960, -1, 48_000, 1f, 1f, new VoiceOps.Place(VoiceOps.Place.Kind.ENTITY, 0, 0, 0, 1, 0f)),
                with(960, -1, 48_000, 1f, 1f, new VoiceOps.Place(VoiceOps.Place.Kind.POINT, 0, 0, 0, 0, Float.POSITIVE_INFINITY)),
                with(960, -1, 48_000, 1f, 1f, new VoiceOps.Place(VoiceOps.Place.Kind.POINT, 0, 0, 0, 0, Float.NaN)))) {
            assertFalse(bad.valid(), bad.toString());
        }
    }

    private static VoiceOps.Play with(int length, int loopFrom, int rate, float gain, float level, VoiceOps.Place place) {
        return new VoiceOps.Play(1, VoiceTesting.HASH, 0, 0, length, loopFrom, rate, gain, "music", level, place);
    }

    @Test
    void answersAreLaidOutAsTheSpecSays() {
        assertArrayEquals(new byte[] {7, 0, 0, 0, 9, 0}, VoiceOps.ready(9));
        assertArrayEquals(new byte[] {7, 0, 0, 0, 9, 1}, VoiceOps.playing(9));
        assertArrayEquals(new byte[] {7, 0, 0, 0, 9, 2, 2, 0, 1, 'x'}, VoiceOps.failed(9, VoiceOps.LATE, "x"));
        assertArrayEquals(new byte[] {8, 1, 0, 0, 0, 0, 0, 48, 2, 0, 0, 1, 0, -1, -1, -1, -1}, VoiceOps.engine(true, "", 48, java.util.List.of(256, -1)));
        assertEquals(200 + 9, VoiceOps.engine(false, "y".repeat(999), -1, java.util.List.of()).length);
    }
}
