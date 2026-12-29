package com.sneakyav.protocol;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The same file in SneakyAV and SneakyAVClient, like the package it tests. */
class VoiceProtocolTest {
    private static final byte[] KEY = new byte[32], NONCE = new byte[16];

    static {
        for (int i = 0; i < 32; i++) KEY[i] = (byte) i;
        for (int i = 0; i < 16; i++) NONCE[i] = (byte) (100 + i);
    }

    private static VoiceCrypto.Keys keys() throws GeneralSecurityException {
        KeyPair server = VoiceCrypto.newKeyPair(), client = VoiceCrypto.newKeyPair();
        byte[] s = VoiceCrypto.publicBytes(server), c = VoiceCrypto.publicBytes(client);
        VoiceCrypto.Keys a = VoiceCrypto.derive(server, c, 7, NONCE, s, c), b = VoiceCrypto.derive(client, s, 7, NONCE, s, c);
        assertArrayEquals(a.clientToServer().getEncoded(), b.clientToServer().getEncoded());
        assertArrayEquals(a.serverToClient().getEncoded(), b.serverToClient().getEncoded());
        assertFalse(Arrays.equals(a.clientToServer().getEncoded(), a.serverToClient().getEncoded()));
        return a;
    }

    @Test
    void messagesDecodeToThemselves() throws IOException {
        for (VoiceMessage m : List.of(new VoiceMessage.Offer(-5, KEY, NONCE, "play.example", 24454), new VoiceMessage.Answer(-5, KEY),
                new VoiceMessage.Rules(3, 14, 7, 28), new VoiceMessage.Speaker(65535, new UUID(1, 2)), new VoiceMessage.Speaker(1, new UUID(1, 2), true), new VoiceMessage.State(2),
                new VoiceMessage.Frame(new byte[]{1, 2, 3}), new VoiceMessage.Sliders(List.of(new VoiceMessage.Slider("music", "Music", "Songs in the streets"),
                        new VoiceMessage.Slider("env", "Birds", ""))), new VoiceMessage.Sound(65535, "music", -1))) {
            byte[] bytes = m.encode();
            VoiceMessage decoded = VoiceMessage.decode(bytes);
            assertEquals(m.getClass(), decoded.getClass());
            assertArrayEquals(bytes, decoded.encode());
            assertThrows(IOException.class, () -> VoiceMessage.decode(Arrays.copyOf(bytes, bytes.length - 1)), m::toString);
            assertThrows(IOException.class, () -> VoiceMessage.decode(Arrays.copyOf(bytes, bytes.length + 1)), m::toString);
        }
        assertNull(VoiceMessage.decode(new byte[]{99}));
        for (String id : List.of("", "Music", "music.1", "a".repeat(17))) {
            assertThrows(IOException.class, () -> VoiceMessage.decode(new VoiceMessage.Sound(1, id, -1).encode()), id);
            assertThrows(IOException.class, () -> VoiceMessage.decode(new VoiceMessage.Sliders(List.of(new VoiceMessage.Slider(id, "", ""))).encode()), id);
        }
        assertThrows(IOException.class, () -> VoiceMessage.decode(new VoiceMessage.Rules(0, Float.NaN, 1, 1).encode()));
    }

    /** Fixed bytes, so a change to either copy of the format shows. */
    @Test
    void wireFormatStaysTheSame() {
        HexFormat hex = HexFormat.of();
        assertEquals("02034160000040e0000041e00000", hex.formatHex(new VoiceMessage.Rules(3, 14, 7, 28).encode()));
        assertEquals("0000000901aabb", hex.formatHex(new VoicePacket.Mic(9, VoicePacket.WHISPER, new byte[]{(byte) 0xAA, (byte) 0xBB}).encode()));
        VoicePacket.Entry e = new VoicePacket.Entry(3, VoicePacket.SHOUT, false, false, 9, 28, 1, 2, 3, new byte[]{(byte) 0xCC});
        ByteBuffer out = ByteBuffer.allocate(e.bytes());
        e.write(out);
        assertEquals("0003020000000901c03f80000040000000404000000001cc", hex.formatHex(out.array()));
        var sealer = new VoiceCrypto.Sealer(new javax.crypto.spec.SecretKeySpec(KEY, 0, 16, "AES"), 7);
        assertEquals("01000000070000000000000001353d6c32b2e43a395ff01921e7021dadda", hex.formatHex(sealer.seal(VoicePacket.HELLO, new byte[]{1}, 1)));
    }

    @Test
    void bundlesDecodeToTheirEntries() throws IOException {
        var near = new VoicePacket.Entry(65535, VoicePacket.WHISPER, false, true, 12, 7.5f, 1.5f, -64, 3e6f, new byte[]{1, 2});
        var call = VoicePacket.Entry.flat(4, VoicePacket.NORMAL, -1, new byte[0]);
        ByteBuffer out = ByteBuffer.allocate(near.bytes() + call.bytes());
        near.write(out);
        call.write(out);
        assertFalse(out.hasRemaining());
        List<VoicePacket.Entry> read = VoicePacket.readBundle(out.array());
        assertEquals(2, read.size());
        assertTrue(read.get(0).onEntity());
        assertFalse(read.get(1).onEntity());
        assertEquals(VoicePacket.WHISPER, read.get(0).mode());
        assertEquals(7.5f, read.get(0).range());
        assertEquals(3e6f, read.get(0).z());
        assertEquals(65535, read.get(0).speaker());
        assertArrayEquals(new byte[]{1, 2}, read.get(0).opus());
        assertTrue(read.get(1).flat());
        assertThrows(IOException.class, () -> VoicePacket.readBundle(Arrays.copyOf(out.array(), out.capacity() - 1)));
        assertThrows(IOException.class, () -> VoicePacket.Mic.decode(new byte[]{0, 0, 0, 1, 9}));
    }

    @Test
    void aPacketOpensOnceAndOnlyUnchanged() throws GeneralSecurityException {
        VoiceCrypto.Keys keys = keys();
        var sealer = new VoiceCrypto.Sealer(keys.clientToServer(), 7);
        var opener = new VoiceCrypto.Opener(keys.clientToServer());
        byte[] p = sealer.seal(VoicePacket.MIC, new byte[]{1, 2, 3, 4}, 3);
        assertEquals(7, VoicePacket.session(p, p.length));
        for (int i = 0; i < p.length; i++) { // the header too
            byte[] bad = p.clone();
            bad[i] ^= 1;
            if (i < 1 || i > 4) assertNull(opener.open(bad, bad.length), "byte " + i);
        }
        assertArrayEquals(new byte[]{1, 2, 3}, opener.open(p, p.length));
        assertNull(opener.open(p, p.length), "a repeat");
        assertNull(new VoiceCrypto.Opener(keys.serverToClient()).open(p, p.length), "the other direction's key");
        assertNull(opener.open(p, 20));
    }

    @Test
    void latePacketsOpenWithinTheWindow() throws GeneralSecurityException {
        VoiceCrypto.Keys keys = keys();
        var sealer = new VoiceCrypto.Sealer(keys.clientToServer(), 7);
        var opener = new VoiceCrypto.Opener(keys.clientToServer());
        byte[][] sent = new byte[3000][];
        for (int i = 0; i < sent.length; i++) sent[i] = sealer.seal(VoicePacket.MIC, new byte[1], 1);
        assertNotNull(opener.open(sent[1500], sent[1500].length));
        assertTrue(opener.newest());
        assertNotNull(opener.open(sent[1400], sent[1400].length));
        assertFalse(opener.newest());
        assertNull(opener.open(sent[1400], sent[1400].length));
        assertNull(opener.open(sent[400], sent[400].length), "too late");
        assertNotNull(opener.open(sent[2600], sent[2600].length), "a jump past the whole window");
        assertNotNull(opener.open(sent[2000], sent[2000].length));
        assertNotNull(opener.open(sent[2700], sent[2700].length));
        assertNull(opener.open(sent[2600], sent[2600].length));
        for (int i = 2701; i < 3000; i++) assertNotNull(opener.open(sent[i], sent[i].length));
        assertNotNull(opener.open(sent[2650], sent[2650].length));
    }

    @Test
    void anAllZeroKeyIsRefused() {
        KeyPair mine = VoiceCrypto.newKeyPair();
        assertThrows(GeneralSecurityException.class, () -> VoiceCrypto.derive(mine, new byte[32], 1, NONCE, KEY, KEY));
    }
}
