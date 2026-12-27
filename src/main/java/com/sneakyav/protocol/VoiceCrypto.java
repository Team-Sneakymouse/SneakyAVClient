package com.sneakyav.protocol;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KDF;
import javax.crypto.KeyAgreement;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.HKDFParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

/**
 * A session's keys and packets. Each side makes an X25519 key pair for the session and sends only the public half, so
 * nobody who reads the game connection (the proxy's hop to the server isn't encrypted) can listen in. HKDF-SHA256 over
 * the shared secret gives one AES-128-GCM key per direction. Who the other side is rests on the game connection: this
 * doesn't stop someone who can change what goes through it.
 */
public final class VoiceCrypto {
    private VoiceCrypto() { }

    public static final int KEY_BYTES = 32, NONCE_BYTES = 16;

    /** What precedes the 32 raw bytes in an encoded X25519 public key. */
    private static final byte[] X509_PREFIX = {0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00};

    /** The two directions' keys. */
    public record Keys(SecretKey clientToServer, SecretKey serverToClient) { }

    public static KeyPair newKeyPair() {
        try {
            return KeyPairGenerator.getInstance("X25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The 32 bytes the other side needs. */
    public static byte[] publicBytes(KeyPair pair) {
        byte[] encoded = pair.getPublic().getEncoded();
        return Arrays.copyOfRange(encoded, encoded.length - KEY_BYTES, encoded.length);
    }

    /** Both sides get the same keys from their own pair and the other's public bytes. Throws for a key that is no good. */
    public static Keys derive(KeyPair mine, byte[] theirs, int session, byte[] nonce, byte[] serverKey, byte[] clientKey)
            throws GeneralSecurityException {
        byte[] encoded = Arrays.copyOf(X509_PREFIX, X509_PREFIX.length + KEY_BYTES);
        System.arraycopy(theirs, 0, encoded, X509_PREFIX.length, KEY_BYTES);
        KeyAgreement agreement = KeyAgreement.getInstance("X25519");
        agreement.init(mine.getPrivate());
        agreement.doPhase(KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(encoded)), true);
        MessageDigest transcript = MessageDigest.getInstance("SHA-256");
        transcript.update("sneakyav voice 1".getBytes(StandardCharsets.US_ASCII));
        transcript.update(ByteBuffer.allocate(4).putInt(session).array());
        transcript.update(nonce);
        transcript.update(serverKey);
        transcript.update(clientKey);
        byte[] salt = transcript.digest(), secret = agreement.generateSecret();
        return new Keys(expand(secret, salt, "client to server"), expand(secret, salt, "server to client"));
    }

    private static SecretKey expand(byte[] secret, byte[] salt, String use) throws GeneralSecurityException {
        byte[] key = KDF.getInstance("HKDF-SHA256").deriveData(HKDFParameterSpec.ofExtract().addSalt(salt).addIKM(secret)
                .thenExpand(use.getBytes(StandardCharsets.US_ASCII), 16));
        return new SecretKeySpec(key, "AES");
    }

    /** The nonce: the packet's type and counter. A counter is never used twice with a key. */
    private static GCMParameterSpec nonce(byte type, long counter) {
        return new GCMParameterSpec(VoicePacket.TAG_BYTES * 8, ByteBuffer.allocate(12).putInt(type).putLong(counter).array());
    }

    private static Cipher cipher() {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Seals one direction's packets, each with the next counter. Any thread. */
    public static final class Sealer {
        private final Cipher cipher = cipher();
        private final SecretKey key;
        private final int session;
        private long counter;

        public Sealer(SecretKey key, int session) {
            this.key = key;
            this.session = session;
        }

        /** A whole packet: the header in the clear (but authenticated), then the first {@code length} bytes of body, sealed. */
        public synchronized byte[] seal(byte type, byte[] body, int length) {
            byte[] packet = new byte[VoicePacket.HEADER_BYTES + length + VoicePacket.TAG_BYTES];
            long c = ++counter;
            ByteBuffer.wrap(packet).put(type).putInt(session).putLong(c);
            try {
                cipher.init(Cipher.ENCRYPT_MODE, key, nonce(type, c));
                cipher.updateAAD(packet, 0, VoicePacket.HEADER_BYTES);
                cipher.doFinal(body, 0, length, packet, VoicePacket.HEADER_BYTES);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
            return packet;
        }
    }

    /** Opens the other direction's packets, each at most once. Any thread. */
    public static final class Opener {
        private static final int WINDOW = 1024;
        private final Cipher cipher = cipher();
        private final SecretKey key;
        private final long[] seen = new long[WINDOW / 64];
        private long highest;
        private boolean newest;

        public Opener(SecretKey key) {
            this.key = key;
        }

        /** The body, or null if the packet is forged, damaged, a repeat, or more than 1,024 packets late. */
        public synchronized byte[] open(byte[] packet, int length) {
            if (length < VoicePacket.HEADER_BYTES + VoicePacket.TAG_BYTES) return null;
            ByteBuffer header = ByteBuffer.wrap(packet);
            byte type = header.get();
            header.getInt();
            long c = header.getLong();
            if (c <= 0 || c <= highest - WINDOW || c <= highest && seen(c)) return null;
            byte[] body;
            try {
                cipher.init(Cipher.DECRYPT_MODE, key, nonce(type, c));
                cipher.updateAAD(packet, 0, VoicePacket.HEADER_BYTES);
                body = cipher.doFinal(packet, VoicePacket.HEADER_BYTES, length - VoicePacket.HEADER_BYTES);
            } catch (AEADBadTagException e) {
                return null;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
            // only now: a forged counter must not push real packets out of the window
            newest = c > highest;
            if (newest) {
                if (c - highest >= WINDOW) Arrays.fill(seen, 0);
                else for (long i = highest + 1; i < c; i++) seen[word(i)] &= ~(1L << i);
                highest = c;
            }
            seen[word(c)] |= 1L << c;
            return body;
        }

        /** Whether the last packet opened was the newest so far: only such a one may move a session to a new address. */
        public synchronized boolean newest() {
            return newest;
        }

        private boolean seen(long c) {
            return (seen[word(c)] & 1L << c) != 0;
        }

        private static int word(long c) {
            return (int) (c & WINDOW - 1) >>> 6;
        }
    }
}
