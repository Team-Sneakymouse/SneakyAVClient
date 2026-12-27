package com.sneakyav.client.voice;

import com.sneakyav.protocol.VoiceCrypto;
import com.sneakyav.protocol.VoiceMessage;
import com.sneakyav.protocol.VoicePacket;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.List;
import java.util.function.Consumer;

/**
 * The connection of one voice session: UDP to the server, and the game connection for as long as UDP doesn't get
 * through. It keeps trying UDP, so voice moves over once it does.
 */
final class VoiceLink implements AutoCloseable {
    static final long HELLO_FAST = 500_000_000L, HELLO_SLOW = 5_000_000_000L;
    /** Three slow HELLOs unanswered: UDP is gone. */
    static final long UDP_SILENCE = 17_000_000_000L;
    private static final int FAST_TRIES = 10;

    private final int session;
    private final VoiceCrypto.Sealer sealer;
    private final VoiceCrypto.Opener opener;
    private final Consumer<VoiceMessage> game;
    private final Consumer<List<VoicePacket.Entry>> heard;
    private volatile DatagramSocket socket;
    private volatile boolean closed, answered;
    private volatile long answeredAt;
    /** What the server's last answer asked to have back. */
    private volatile long token;

    /**
     * Answers {@code offer} and starts. {@code host} is where the game is connected, used if the offer names no other;
     * {@code game} sends through the game connection; {@code heard} gets what arrives, on this link's thread or whoever
     * calls {@link #receive}.
     */
    VoiceLink(VoiceMessage.Offer offer, String host, Consumer<VoiceMessage> game, Consumer<List<VoicePacket.Entry>> heard)
            throws GeneralSecurityException {
        KeyPair mine = VoiceCrypto.newKeyPair();
        byte[] key = VoiceCrypto.publicBytes(mine);
        VoiceCrypto.Keys keys = VoiceCrypto.derive(mine, offer.serverKey(), offer.session(), offer.nonce(), offer.serverKey(), key);
        session = offer.session();
        sealer = new VoiceCrypto.Sealer(keys.clientToServer(), session);
        opener = new VoiceCrypto.Opener(keys.serverToClient());
        this.game = game;
        this.heard = heard;
        game.accept(new VoiceMessage.Answer(session, key));
        String to = offer.host().isEmpty() ? host : offer.host();
        if (offer.port() != 0 && !to.isEmpty()) Thread.ofPlatform().daemon().name("SneakyAV voice in").start(() -> udp(to, offer.port()));
    }

    /** Whether voice goes over UDP now. */
    boolean overUdp() {
        return answered && System.nanoTime() - answeredAt < UDP_SILENCE;
    }

    void send(VoicePacket.Mic mic) {
        if (closed) return;
        byte[] body = mic.encode(), packet = sealer.seal(VoicePacket.MIC, body, body.length);
        DatagramSocket s = socket;
        if (s != null && overUdp()) {
            try {
                s.send(new DatagramPacket(packet, packet.length));
                return;
            } catch (IOException e) {
                answered = false; // the network changed: through the game until UDP answers again
            }
        }
        game.accept(new VoiceMessage.Frame(packet));
    }

    /** A packet from the server, whichever way it came. */
    void receive(byte[] packet, int length) {
        if (closed || VoicePacket.session(packet, length) != session) return;
        byte[] body = opener.open(packet, length);
        if (body == null) return;
        if (packet[0] == VoicePacket.HELLO_ACK) {
            try {
                token = VoicePacket.readToken(body);
            } catch (IOException e) {
                return;
            }
            answeredAt = System.nanoTime();
            answered = true;
        } else if (packet[0] == VoicePacket.BUNDLE) {
            try {
                heard.accept(VoicePacket.readBundle(body));
            } catch (IOException e) {
                // sealed by the server and still wrong: a newer server; this packet is skipped
            }
        }
    }

    private void udp(String host, int port) {
        byte[] buffer = new byte[VoicePacket.MAX_BYTES + 1];
        while (!closed) {
            try (DatagramSocket s = new DatagramSocket()) {
                s.connect(new InetSocketAddress(host, port));
                s.setSoTimeout(100);
                socket = s;
                if (closed) return;
                long due = System.nanoTime();
                long told = 0; // the token it has back
                for (int tries = 0; !closed; ) {
                    long now = System.nanoTime();
                    boolean up = overUdp();
                    long echo = up ? token : 0;
                    if (now >= due || up && echo != told) {
                        byte[] hello = sealer.seal(VoicePacket.HELLO, VoicePacket.token(echo), 8);
                        s.send(new DatagramPacket(hello, hello.length));
                        told = echo;
                        due = now + (up || ++tries > FAST_TRIES ? HELLO_SLOW : HELLO_FAST);
                    }
                    DatagramPacket p = new DatagramPacket(buffer, buffer.length);
                    try {
                        s.receive(p);
                    } catch (SocketTimeoutException e) {
                        continue;
                    }
                    if (p.getLength() <= VoicePacket.MAX_BYTES) receive(buffer, p.getLength());
                }
            } catch (IOException | IllegalArgumentException e) {
                // no network, no such host, or nobody at the port: a new socket after a while
                answered = false;
            }
            socket = null;
            try {
                if (!closed) Thread.sleep(2000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        DatagramSocket s = socket;
        if (s != null) s.close();
    }
}
