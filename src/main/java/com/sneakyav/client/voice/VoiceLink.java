package com.sneakyav.client.voice;

import com.sneakyav.protocol.VoiceCrypto;
import com.sneakyav.protocol.VoiceMessage;
import com.sneakyav.protocol.VoicePacket;

import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
     * Where voice may be sent, so a server can't point players' games at other machines: the address the game is connected
     * to ({@code connected}, numeric), by itself, by a name that resolves to it or by saying nothing; or a host the player
     * allowed ({@code -Dsneakyav.allowedHosts}). Null = nowhere, and voice stays on the game connection. Looks names up.
     */
    static InetAddress target(String host, int port, String connected, Set<String> allowed) {
        if (port < 1024 || port > 65535 || connected.isEmpty()) return null;
        try {
            InetAddress server = InetAddress.getByName(connected);
            if (host.isEmpty() || host.equals(connected)) return server;
            if (allowed.contains(host.toLowerCase(Locale.ROOT))) return InetAddress.getByName(host);
            if (host.indexOf(':') >= 0 || !host.matches("[A-Za-z0-9.-]{1,253}") || host.matches("[0-9.]+")) return null;
            return Arrays.asList(InetAddress.getAllByName(host)).contains(server) ? server : null;
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /**
     * Answers {@code offer} and starts. {@code connected} and {@code allowed} as in {@link #target}; {@code game} sends
     * through the game connection; {@code heard} gets what arrives, on this link's thread or whoever calls
     * {@link #receive}.
     */
    VoiceLink(VoiceMessage.Offer offer, String connected, Set<String> allowed, Consumer<VoiceMessage> game,
            Consumer<List<VoicePacket.Entry>> heard) throws GeneralSecurityException {
        KeyPair mine = VoiceCrypto.newKeyPair();
        byte[] key = VoiceCrypto.publicBytes(mine);
        VoiceCrypto.Keys keys = VoiceCrypto.derive(mine, offer.serverKey(), offer.session(), offer.nonce(), offer.serverKey(), key);
        session = offer.session();
        sealer = new VoiceCrypto.Sealer(keys.clientToServer(), session);
        opener = new VoiceCrypto.Opener(keys.serverToClient());
        this.game = game;
        this.heard = heard;
        game.accept(new VoiceMessage.Answer(session, key));
        if (offer.port() != 0) Thread.ofPlatform().daemon().name("SneakyAV voice in").start(() -> {
            InetAddress to = target(offer.host(), offer.port(), connected, allowed);
            if (to != null) udp(to, offer.port());
            else LoggerFactory.getLogger("SneakyAV").warn("SneakyAV voice: the server named an address that isn't its own; voice goes through the game connection");
        });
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

    private void udp(InetAddress host, int port) {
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
