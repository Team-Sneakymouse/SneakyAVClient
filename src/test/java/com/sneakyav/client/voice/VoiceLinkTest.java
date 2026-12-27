package com.sneakyav.client.voice;

import com.sneakyav.protocol.VoiceCrypto;
import com.sneakyav.protocol.VoiceMessage;
import com.sneakyav.protocol.VoicePacket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** The link against a stand-in for the server. */
class VoiceLinkTest {
    private final KeyPair server = VoiceCrypto.newKeyPair();
    private final BlockingQueue<VoiceMessage> game = new LinkedBlockingQueue<>();
    private final BlockingQueue<List<VoicePacket.Entry>> heard = new LinkedBlockingQueue<>();
    private final DatagramSocket socket;
    private VoiceCrypto.Sealer sealer;
    private VoiceCrypto.Opener opener;
    private VoiceLink link;
    private DatagramPacket last;

    VoiceLinkTest() throws Exception {
        socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        socket.setSoTimeout(3000);
    }

    private void connect(int port) throws Exception {
        byte[] nonce = new byte[16], key = VoiceCrypto.publicBytes(server);
        link = new VoiceLink(new VoiceMessage.Offer(42, key, nonce, "", port), "127.0.0.1", Set.of(), game::add, heard::add);
        VoiceMessage.Answer a = (VoiceMessage.Answer) game.poll(1, TimeUnit.SECONDS);
        VoiceCrypto.Keys keys = VoiceCrypto.derive(server, a.clientKey(), 42, nonce, key, a.clientKey());
        sealer = new VoiceCrypto.Sealer(keys.serverToClient(), 42);
        opener = new VoiceCrypto.Opener(keys.clientToServer());
    }

    private byte[] receive(byte type) throws Exception {
        last = new DatagramPacket(new byte[1500], 1500);
        socket.receive(last);
        assertEquals(type, last.getData()[0]);
        byte[] body = opener.open(last.getData(), last.getLength());
        assertNotNull(body);
        return body;
    }

    private void send(byte type, byte[] body) throws Exception {
        byte[] p = sealer.seal(type, body, body.length);
        socket.send(new DatagramPacket(p, p.length, last.getSocketAddress()));
    }

    private static void await(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 300 && !what.getAsBoolean(); i++) Thread.sleep(10);
        assertTrue(what.getAsBoolean());
    }

    @AfterEach
    void tearDown() {
        link.close();
        socket.close();
    }

    private final VoicePacket.Mic mic = new VoicePacket.Mic(1, VoicePacket.NORMAL, new byte[]{5});

    @Test
    void itUsesTheGameUntilUdpAnswersAndThenUdp() throws Exception {
        connect(socket.getLocalPort());
        assertEquals(0, VoicePacket.readToken(receive(VoicePacket.HELLO)));
        link.send(mic);
        VoiceMessage.Frame f = (VoiceMessage.Frame) game.poll(1, TimeUnit.SECONDS);
        assertEquals(1, VoicePacket.Mic.decode(opener.open(f.packet(), f.packet().length)).seq());

        send(VoicePacket.HELLO_ACK, VoicePacket.token(77));
        assertEquals(77, VoicePacket.readToken(receive(VoicePacket.HELLO)), "given back at once");
        assertTrue(link.overUdp());
        link.send(mic);
        assertEquals(5, VoicePacket.Mic.decode(receive(VoicePacket.MIC)).opus()[0]);
        assertTrue(game.isEmpty());

        send(VoicePacket.HELLO_ACK, VoicePacket.token(78)); // our address changed on the way
        assertEquals(78, VoicePacket.readToken(receive(VoicePacket.HELLO)));
    }

    @Test
    void itHearsWhatComesEitherWayOnceAndNothingForged() throws Exception {
        connect(socket.getLocalPort());
        receive(VoicePacket.HELLO);
        VoicePacket.Entry e = VoicePacket.Entry.flat(3, 0, 9, new byte[]{1});
        ByteBuffer b = ByteBuffer.allocate(e.bytes());
        e.write(b);
        send(VoicePacket.BUNDLE, b.array());
        assertEquals(3, heard.poll(2, TimeUnit.SECONDS).getFirst().speaker());
        byte[] p = sealer.seal(VoicePacket.BUNDLE, b.array(), b.capacity());
        byte[] forged = p.clone();
        forged[15] ^= 1;
        link.receive(forged, forged.length);
        link.receive(p, p.length);
        link.receive(p, p.length);
        assertEquals(1, heard.size());
        link.close();
        byte[] q = sealer.seal(VoicePacket.BUNDLE, b.array(), b.capacity());
        link.receive(q, q.length);
        assertEquals(1, heard.size(), "closed");
    }

    @Test
    void aServerCantPointItAnywhereElse() throws Exception {
        connect(socket.getLocalPort());
        InetAddress own = InetAddress.getByName("127.0.0.1");
        assertEquals(own, VoiceLink.target("", 24454, "127.0.0.1", Set.of()));
        assertEquals(own, VoiceLink.target("127.0.0.1", 24454, "127.0.0.1", Set.of()));
        assertEquals(own, VoiceLink.target("localhost", 24454, "127.0.0.1", Set.of()));
        assertNull(VoiceLink.target("localhost", 24454, "192.0.2.1", Set.of()));
        assertEquals(own, VoiceLink.target("LOCALHOST", 24454, "192.0.2.1", Set.of("localhost")));
        for (String other : new String[]{"192.168.0.1", "::1", "2130706433", "a b"}) assertNull(VoiceLink.target(other, 24454, "192.0.2.1", Set.of()), other);
        assertNull(VoiceLink.target("", 53, "127.0.0.1", Set.of()));
        assertNull(VoiceLink.target("", 24454, "", Set.of()));
    }

    @Test
    void withNobodyAtThePortTheGameCarriesIt() throws Exception {
        int free = socket.getLocalPort();
        socket.close();
        connect(free);
        Thread.sleep(200);
        link.send(mic);
        assertInstanceOf(VoiceMessage.Frame.class, game.poll(1, TimeUnit.SECONDS));
        await(() -> !link.overUdp());
    }
}
