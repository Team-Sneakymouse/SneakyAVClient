package com.sneakyav.client.video.media;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpSegmentSourceTest {
    private HttpServer server;
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        server.createContext("/v/bad/", ex -> { // not IVF
            ex.sendResponseHeaders(200, 40);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(new byte[40]);
            }
        });
        server.createContext("/v/stall/", ex -> { // a header, then nothing
            ex.sendResponseHeaders(200, 1000);
            OutputStream o = ex.getResponseBody();
            o.write(IvfReaderTest.ivf(new byte[][]{}), 0, 32);
            o.flush();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            ex.close();
        });
        server.createContext("/v/chunked/", ex -> { // no Content-Length
            ex.sendResponseHeaders(200, 0);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(IvfReaderTest.ivf(new byte[][]{{1}}));
            }
        });
        server.createContext("/v/huge/", ex -> { // says more than any segment may be, sends nothing
            ex.sendResponseHeaders(200, com.sneakyav.protocol.VideoMessage.MAX_SEGMENT + 1);
            ex.getResponseBody().flush();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            ex.close();
        });
        server.createContext("/v/good/", ex -> {
            byte[] ivf = IvfReaderTest.ivf(new byte[][]{{1}, {2}});
            ex.sendResponseHeaders(200, ivf.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(ivf);
            }
        });
        server.createContext("/v/limited/", ex -> { // what the plugin's origin answers past a player's rate
            ex.getResponseHeaders().add("Retry-After", ex.getRequestURI().getPath().contains("/s1080/") ? "60" : "2");
            ex.sendResponseHeaders(429, -1);
            ex.close();
        });
        server.createContext("/v/busy/", ex -> {
            ex.getResponseHeaders().add("Retry-After", "3");
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    private HttpSegmentSource source(String feed) {
        return new HttpSegmentSource("", server.getAddress().getPort(), "/v/" + feed + "/7", "tok", "127.0.0.1", Set.of());
    }

    @Test
    void aBadHeaderIsAnErrorAndTheConnectionIsReleased() {
        assertThrows(IOException.class, () -> source("bad").open("s360", 0, 0));
    }

    @Test
    void aSegmentNeedsAContentLengthWithinTheBoundBeforeAnythingIsRead() throws IOException {
        assertTrue(assertThrows(IOException.class, () -> source("chunked").open("s360", 0, 0)).getMessage().contains("Content-Length"));
        IOException huge = assertThrows(IOException.class, () -> source("huge").open("s360", 0, 0));
        assertTrue(String.valueOf(huge.getMessage()).contains("Content-Length"), huge.toString());
        try (FrameStream f = source("good").open("s360", 0, 0)) {
            assertEquals(1, f.next().data()[0]);
            assertEquals(2, f.next().data()[0]);
            assertEquals(null, f.next());
        }
    }

    @Test
    void aBodyThatStallsIsCutOff() throws IOException {
        FrameStream s = source("stall").open("s360", 0, 0);
        long t0 = System.nanoTime();
        IOException e = assertThrows(IOException.class, s::next);
        long waited = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(waited >= HttpSegmentSource.STALL_MS - 500 && waited < HttpSegmentSource.STALL_MS + 3000, waited + " ms");
        assertTrue(String.valueOf(e.getMessage()).contains("stalled"), e.toString());
    }

    @Test
    void aFreshTokenIsUsedFromTheNextRequest() throws IOException {
        HttpSegmentSource s = source("demo");
        assertTrue(s.uri("s360", 3).toString().endsWith("/v/demo/7/s360/3.ivf?t=tok"));
        s.setToken("fresh.123.x_y");
        assertTrue(s.uri("s360", 3).toString().endsWith("?t=fresh.123.x_y"));
        assertThrows(SecurityException.class, () -> s.setToken("bad token&x=1"));
    }

    @Test
    void overTheRateIsBusyNotAFailureWaitingAsAskedUpToTenSeconds() {
        SegmentSource.Busy b = assertThrows(SegmentSource.Busy.class, () -> source("limited").open("s360", 0, 0));
        org.junit.jupiter.api.Assertions.assertEquals(2000, b.retryAfterMs);
        SegmentSource.Busy capped = assertThrows(SegmentSource.Busy.class, () -> source("limited").open("s1080", 0, 0));
        org.junit.jupiter.api.Assertions.assertEquals(10_000, capped.retryAfterMs);
    }

    @Test
    void busyIsItsOwnErrorWithTheWaitAsked() {
        SegmentSource.Busy b = assertThrows(SegmentSource.Busy.class, () -> source("busy").open("s360", 0, 0));
        org.junit.jupiter.api.Assertions.assertEquals(3000, b.retryAfterMs);
    }

    @Test
    void aPublicHostNameIsAcceptedOnlyIfItIsThisServer() throws IOException {
        int port = server.getAddress().getPort();
        // a name that resolves to the server we're connected to: fetched from that address
        HttpSegmentSource local = new HttpSegmentSource("localhost", port, "/v/demo/7", "tok", "127.0.0.1", Set.of());
        local.authorize();
        assertTrue(local.uri("s360", 0).toString().startsWith("http://127.0.0.1:" + port + "/"), local.uri("s360", 0).toString());
        // a name that resolves elsewhere: refused when first used
        HttpSegmentSource elsewhere = new HttpSegmentSource("localhost", port, "/v/demo/7", "tok", "192.0.2.10", Set.of());
        assertThrows(SecurityException.class, elsewhere::authorize);
        assertThrows(SecurityException.class, () -> elsewhere.uri("s360", 0)); // and every request after
        // unless the player allowed it: then by name
        HttpSegmentSource allowed = new HttpSegmentSource("localhost", port, "/v/demo/7", "tok", "192.0.2.10", Set.of("localhost"));
        assertTrue(allowed.uri("s360", 0).toString().startsWith("http://localhost:" + port + "/"));
        // another numeric address is never accepted, and is refused at once
        assertThrows(SecurityException.class, () -> new HttpSegmentSource("192.0.2.99", port, "/v/demo/7", "tok", "192.0.2.10", Set.of()));
        // the path names one version of one feed, nothing else
        assertThrows(SecurityException.class, () -> new HttpSegmentSource("", port, "/v/demo", "tok", "127.0.0.1", Set.of()));
        assertThrows(SecurityException.class, () -> new HttpSegmentSource("", port, "/v/demo/7/x", "tok", "127.0.0.1", Set.of()));
        assertThrows(SecurityException.class, () -> new HttpSegmentSource("", port, "/v/demo/12345678901234567890", "tok", "127.0.0.1", Set.of()));
    }

    @Test
    void aRequestBeforeTheHostIsCheckedWaitsAndLooksNothingUp() throws Exception {
        int port = server.getAddress().getPort();
        HttpSegmentSource named = new HttpSegmentSource("localhost", port, "/v/good/7", "tok", "127.0.0.1", Set.of());
        int before = HttpSegmentSource.LOOKUPS.get();
        java.util.concurrent.CompletableFuture<FrameStream> opened = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return named.open("s360", 0, 0);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        Thread.sleep(300);
        assertTrue(!opened.isDone(), "waits for the check");
        org.junit.jupiter.api.Assertions.assertEquals(before, HttpSegmentSource.LOOKUPS.get(), "and looks nothing up itself");
        named.authorize(); // the one lookup (the module's worker does this at PLAY)
        org.junit.jupiter.api.Assertions.assertEquals(before + 1, HttpSegmentSource.LOOKUPS.get());
        try (FrameStream s = opened.get(10, java.util.concurrent.TimeUnit.SECONDS)) {
            assertTrue(s.next() != null);
        }
        org.junit.jupiter.api.Assertions.assertEquals(before + 1, HttpSegmentSource.LOOKUPS.get());
    }

    @Test
    void onlyTheDocumentedPathsAndPortsAreAccepted() {
        assertThrows(SecurityException.class, () -> new HttpSegmentSource("", 25880, "/x/demo", "tok", "127.0.0.1", Set.of()));
        assertThrows(SecurityException.class, () -> new HttpSegmentSource("", 25880, "/v/demo/more", "tok", "127.0.0.1", Set.of()));
        assertThrows(SecurityException.class, () -> new HttpSegmentSource("", 22, "/v/demo/7", "tok", "127.0.0.1", Set.of()));
        assertThrows(SecurityException.class, () -> new HttpSegmentSource("", 443, "/v/demo/7", "tok", "127.0.0.1", Set.of()));
        new HttpSegmentSource("", 80, "/v/demo/7", "tok", "127.0.0.1", Set.of());
        new HttpSegmentSource("", 25880, "/v/My-feed_2/" + Long.MAX_VALUE, "tok", "127.0.0.1", Set.of());
    }

    @Test
    void theRateCapSpreadsReadsOverTime() {
        long[] now = {0};
        RateCap cap = new RateCap(1000, () -> now[0]);
        assertEquals(1_000_000_000L, cap.reserve(1000)); // it starts empty: a second's worth takes a second
        now[0] = 1_000_000_000L;
        assertEquals(500_000_000L, cap.reserve(500)); // the next 500 bytes: half a second later
        now[0] = 4_000_000_000L;
        assertEquals(0, cap.reserve(1000)); // earned back, but never more than a second's worth
        assertEquals(1_000_000L, cap.reserve(1));
    }
}
