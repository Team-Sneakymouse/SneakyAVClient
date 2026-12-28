package com.sneakyav.protocol;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.UUID;

/**
 * Messages on {@value AvProtocol#VOICE}: they set voice up and say who is who. The voice itself goes over UDP as
 * {@link VoicePacket}s, or inside FRAME through the game connection when UDP doesn't get through.
 *
 * <pre>
 * s->c OFFER(session, serverKey, nonce, host, port)  start voice; host "" = the address joined, port 0 = no UDP
 * c->s ANSWER(session, clientKey)                    both sides now have the session's keys ({@link VoiceCrypto})
 * s->c RULES(flags, normal, whisper, shout)          what the player may do, and how far each way of talking carries
 * s->c SPEAKER(id, player)                           whose voice the id in a bundle is, before its first bundle
 * c->s STATE(flags)                                  muted, deafened (a deafened player is sent no voice)
 * both FRAME(packet)                                 one sealed VoicePacket through the game connection
 * </pre>
 */
public sealed interface VoiceMessage {
    String MODULE = "voice";
    int VERSION = 1;

    int OFFER = 0, ANSWER = 1, RULES = 2, SPEAKER = 3, STATE = 4, FRAME = 5;

    /**
     * RULES flags. VANISHED: only those who can see the vanished player hear them nearby, unless AUDIBLE says everyone
     * does. The player is shown which.
     */
    int MAY_TALK = 1, MAY_SHOUT = 2, VANISHED = 4, AUDIBLE = 8;
    /** STATE flags. */
    int MUTED = 1, DEAFENED = 2;

    byte[] encode();

    record Offer(int session, byte[] serverKey, byte[] nonce, String host, int port) implements VoiceMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(OFFER, out -> {
                out.writeInt(session);
                out.write(serverKey, 0, VoiceCrypto.KEY_BYTES);
                out.write(nonce, 0, VoiceCrypto.NONCE_BYTES);
                out.writeUTF(host);
                out.writeShort(port);
            });
        }
    }

    record Answer(int session, byte[] clientKey) implements VoiceMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(ANSWER, out -> {
                out.writeInt(session);
                out.write(clientKey, 0, VoiceCrypto.KEY_BYTES);
            });
        }
    }

    record Rules(int flags, float normal, float whisper, float shout) implements VoiceMessage {
        public boolean has(int flag) {
            return (flags & flag) != 0;
        }

        @Override
        public byte[] encode() {
            return AvProtocol.encode(RULES, out -> {
                out.writeByte(flags);
                out.writeFloat(normal);
                out.writeFloat(whisper);
                out.writeFloat(shout);
            });
        }
    }

    record Speaker(int id, UUID player) implements VoiceMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(SPEAKER, out -> {
                out.writeShort(id);
                out.writeLong(player.getMostSignificantBits());
                out.writeLong(player.getLeastSignificantBits());
            });
        }
    }

    record State(int flags) implements VoiceMessage {
        public boolean has(int flag) {
            return (flags & flag) != 0;
        }

        @Override
        public byte[] encode() {
            return AvProtocol.encode(STATE, out -> out.writeByte(flags));
        }
    }

    record Frame(byte[] packet) implements VoiceMessage {
        @Override
        public byte[] encode() {
            return AvProtocol.encode(FRAME, out -> {
                out.writeInt(packet.length);
                out.write(packet);
            });
        }
    }

    /** Decodes one message; {@code null} for a type this version doesn't know. Throws on malformed input. */
    static VoiceMessage decode(byte[] data) throws IOException {
        DataInputStream in = AvProtocol.in(data);
        VoiceMessage m = switch (in.readUnsignedByte()) {
            case OFFER -> new Offer(in.readInt(), fixed(in, VoiceCrypto.KEY_BYTES), fixed(in, VoiceCrypto.NONCE_BYTES),
                    AvProtocol.readUTF(in), in.readUnsignedShort());
            case ANSWER -> new Answer(in.readInt(), fixed(in, VoiceCrypto.KEY_BYTES));
            case RULES -> new Rules(in.readUnsignedByte(), range(in), range(in), range(in));
            case SPEAKER -> new Speaker(in.readUnsignedShort(), new UUID(in.readLong(), in.readLong()));
            case STATE -> new State(in.readUnsignedByte());
            case FRAME -> new Frame(AvProtocol.readBytes(in, VoicePacket.MAX_BYTES));
            default -> null;
        };
        if (m != null) AvProtocol.end(in);
        return m;
    }

    private static byte[] fixed(DataInputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        in.readFully(b);
        return b;
    }

    private static float range(DataInputStream in) throws IOException {
        float r = in.readFloat();
        if (!(r >= 0 && r <= VoicePacket.MAX_RANGE)) throw new IOException("range " + r);
        return r;
    }
}
