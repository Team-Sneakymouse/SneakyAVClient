package com.sneakysoundclient;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CharacterNamesTest {

    private static final UUID ADA = new UUID(1, 2);
    /** all = true, one player named "Ada", as the protocol's example has it, after the type byte. */
    private static final byte[] EXAMPLE = HexFormat.of().parseHex("010001" + "0000000000000001" + "0000000000000002" + "0003416461");

    private static void read(CharacterNames names, byte[] bytes) throws IOException {
        names.read(new DataInputStream(new ByteArrayInputStream(bytes)));
    }

    private static byte[] one(boolean all, UUID id, String name) {
        byte[] bytes = SneakySoundClient.bytes(SneakySoundClient.NAMES, out -> {
            out.writeBoolean(all);
            out.writeShort(1);
            out.writeLong(id.getMostSignificantBits());
            out.writeLong(id.getLeastSignificantBits());
            out.writeUTF(name);
        });
        return Arrays.copyOfRange(bytes, 1, bytes.length);
    }

    @Test
    void namesAreKeptChangedAndRemovedUntilDisconnect() throws IOException {
        CharacterNames names = new CharacterNames();
        assertNull(names.of(ADA), "no NAMES yet: the tab list may be used");
        read(names, EXAMPLE);
        assertEquals("Ada", names.of(ADA));
        UUID other = new UUID(3, 4);
        assertEquals("", names.of(other), "not named: not the tab list's either");
        read(names, one(false, other, "Bo"));
        assertEquals("Ada", names.of(ADA));
        assertEquals("Bo", names.of(other));
        read(names, one(false, ADA, ""));
        assertEquals("", names.of(ADA));
        read(names, one(true, ADA, "Ada"));
        assertEquals("", names.of(other));
        names.clear();
        assertNull(names.of(ADA));
    }

    @Test
    void aWrongMessageChangesNothing() {
        CharacterNames names = new CharacterNames();
        byte[] extra = Arrays.copyOf(EXAMPLE, EXAMPLE.length + 1);
        byte[] cut = Arrays.copyOf(EXAMPLE, EXAMPLE.length - 1);
        byte[] many = {1, 1, 1};
        byte[] negative = {1, -1, -1};
        for (byte[] bad : new byte[][] {extra, cut, many, negative, one(true, ADA, "a".repeat(65))}) {
            assertThrows(IOException.class, () -> read(names, bad));
            assertNull(names.of(ADA));
        }
    }

    @Test
    void aNameThatIsNotPlainTextRefusesTheWholeMessage() throws IOException {
        CharacterNames names = new CharacterNames();
        read(names, EXAMPLE);
        for (String odd : new String[] {" Bo", "Bo ", "B\no", "\u00A7cBo", "B\u200Bo", "B\u2028o", "B\uD800", "\u00A0Bo"}) {
            byte[] bytes = SneakySoundClient.bytes(SneakySoundClient.NAMES, out -> {
                out.writeBoolean(true);
                out.writeShort(1);
                out.writeLong(9);
                out.writeLong(9);
                out.writeUTF(odd);
            });
            assertThrows(IOException.class, () -> read(names, Arrays.copyOfRange(bytes, 1, bytes.length)), odd);
            assertEquals("Ada", names.of(ADA));
        }
        read(names, one(false, ADA, "Ada of the \uD83D\uDD25"));
    }
}
