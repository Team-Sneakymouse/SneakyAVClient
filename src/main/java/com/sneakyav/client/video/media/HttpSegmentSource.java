package com.sneakyav.client.video.media;

import com.sneakyav.protocol.VideoMessage;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Fetches segments from the server's own origin. The client never takes a URL from the server: it gets a feed path and
 * a token and builds the URL itself. The whole policy:
 * <ul>
 *   <li>URL: {@code http://host:port/v/<feed>/<rendition>/<n>.ivf?t=<token>}, nothing else: the path from PLAY must be
 *       exactly {@code /v/<feed>} (feed {@code [A-Za-z0-9_-]{1,64}}, as the plugin names them), the rendition and
 *       token are checked the same way.</li>
 *   <li>Port: 80, or 1024 to 65535 (no other well-known service port).</li>
 *   <li>Host, and how it is resolved: the game server's own address (numeric, no lookup); another name only if it
 *       resolves to that address, checked once on the first fetch, after which the numeric address is used (DNS
 *       can't move it later); or a name on the player's allowlist ({@code sneakyav.allowedHosts}, a CDN), fetched
 *       by name, the player having chosen to trust that host and its DNS. Another numeric address: never.</li>
 *   <li>Transfer: no redirects; a segment must come with a Content-Length (so not chunked) of at most
 *       {@link VideoMessage#MAX_SEGMENT} (the protocol's bound on any segment; the manifest has no tighter one), and
 *       nothing past it is read; a body that stalls {@link #STALL_MS} is cut off.</li>
 *   <li>Budget, for every HTTP fetch of this client together: at most {@link #MAX_OPEN} requests open at once (a
 *       playing screen holds one while it decodes the segment), {@link #MAX_REQUESTS_PER_SECOND} started per second,
 *       and {@link #MAX_BYTES_PER_SECOND} (default 32 MiB/s, {@code sneakyav.httpMiBps}) charged per second, always
 *       before the bytes are read: {@link #HEADER_ALLOWANCE} for every request when it starts (whether it then fails or
 *       not), headers past that allowance once they are in, and a segment's whole Content-Length before its body is
 *       read. Error bodies are never read. Both rates start empty and allow a second's worth at most in a burst, so
 *       over any t seconds at most (t + 1) times the rate is charged. Faster is slowed down, which makes segments
 *       late, so the player skips. Not charged: TCP and TLS overhead, and what the JDK reads ahead of us on a
 *       response it then closes (at most its buffer).</li>
 * </ul>
 * So a server can't make players fetch arbitrary URLs, scan their LAN, leak their address to third parties or use
 * their bandwidth without bound. The host is the game server the player chose to join (or one the player
 * allowlisted), the same trust boundary as a server resource pack.
 */
public final class HttpSegmentSource implements SegmentSource {
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    /** /v/feed/version: one version of a feed (its URLs and tokens open nothing of another). */
    static final Pattern PATH = Pattern.compile("/v/[A-Za-z0-9_-]{1,64}/[0-9]{1,19}");
    static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_.~-]{0,400}");
    static final Pattern RENDITION = Pattern.compile("[A-Za-z0-9_]{1,32}");

    /** A body that sends nothing for this long is cut off (the request timeout only covers the headers). */
    static final long STALL_MS = 5000;
    /** Charged for every request before it starts: its request and the response's status line and headers, as usual. */
    static final long HEADER_ALLOWANCE = 1024;
    /** What all HTTP fetches together may read per second. */
    static final long MAX_BYTES_PER_SECOND = Long.getLong("sneakyav.httpMiBps", 32L) << 20;
    private static final RateCap RATE = new RateCap(MAX_BYTES_PER_SECOND, System::nanoTime);
    /** Requests open at once and started per second, for every HTTP fetch together. */
    static final int MAX_OPEN = 16, MAX_REQUESTS_PER_SECOND = 20;
    private static final java.util.concurrent.Semaphore OPEN = new java.util.concurrent.Semaphore(MAX_OPEN);
    private static final RateCap REQUESTS = new RateCap(MAX_REQUESTS_PER_SECOND, System::nanoTime);
    private static final java.util.concurrent.ScheduledExecutorService WATCHDOG =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sneakyav-http-watchdog");
                t.setDaemon(true);
                return t;
            });

    /** Where segments come from; null until a host name that isn't on the allowlist has been checked. */
    /**
     * The checked base URL: known at once for the connected host or an allowed one, else once {@link #authorize} has
     * looked the name up (the one lookup for this PLAY; requests wait for it and never look anything up themselves).
     */
    private final java.util.concurrent.CompletableFuture<String> base = new java.util.concurrent.CompletableFuture<>();
    /** Host-name lookups made (for tests). */
    static final java.util.concurrent.atomic.AtomicInteger LOOKUPS = new java.util.concurrent.atomic.AtomicInteger();
    private final String host, connectedHost, path;
    private final int port;
    private volatile String token;

    /**
     * Which host segments come from:
     * <ul>
     *   <li>empty, or the game server's own address: the game server's address;</li>
     *   <li>a host on the player's allowlist ({@code sneakyav.allowedHosts}, for a CDN): that host, by name;</li>
     *   <li>any other name: checked off the client thread ({@link #authorize}, which the module starts at PLAY). If
     *       it resolves to the game server's address, segments come from that address (the name only says where; DNS
     *       can't redirect them later), else it is refused: the screen goes and the server is told
     *       (TRANSPORT_FAILED), as for a refused address.</li>
     * </ul>
     * @param host          host from PLAY; empty means the connected host
     * @param connectedHost the numeric address of the game server this client is connected to
     * @param allowedHosts  other hosts the player's mod accepts (lower case)
     */
    public HttpSegmentSource(String host, int port, String path, String token, String connectedHost, Set<String> allowedHosts) {
        String h = host.isEmpty() ? connectedHost : host;
        if (h == null || h.isEmpty()) throw new SecurityException("no origin host");
        if (!PATH.matcher(path).matches()) throw new SecurityException("bad path");
        if (!TOKEN.matcher(token).matches()) throw new SecurityException("bad token");
        if (!portAllowed(port)) throw new SecurityException("port " + port + " not allowed");
        if (!h.matches("[A-Za-z0-9.:-]{1,253}")) throw new SecurityException("bad host");
        this.host = h;
        this.connectedHost = connectedHost;
        this.port = port;
        this.path = path;
        this.token = token;
        if (h.equalsIgnoreCase(connectedHost) || allowedHosts.contains(h.toLowerCase(Locale.ROOT))) base.complete(base(h));
        else if (isLiteral(h)) throw new SecurityException("origin host not allowed: " + h); // another address: never
    }

    /** 80, or 1024 to 65535. */
    static boolean portAllowed(int port) {
        return port == 80 || (port >= 1024 && port <= 65535);
    }

    private String base(String h) {
        return "http://" + (h.indexOf(':') >= 0 ? "[" + h + "]" : h) + ":" + port + path;
    }

    private static boolean isLiteral(String h) {
        return h.indexOf(':') >= 0 || h.matches("[0-9.]+");
    }

    /** True while the host is a name not checked yet ({@link #authorize}). */
    public boolean needsCheck() {
        return !base.isDone();
    }

    /**
     * Worker thread: checks a host name against the game server's address (a lookup). Throws SecurityException if it
     * resolves elsewhere, IOException if it doesn't resolve.
     */
    public synchronized void authorize() throws IOException {
        if (!base.isDone()) {
            try {
                LOOKUPS.incrementAndGet();
                java.net.InetAddress server = java.net.InetAddress.getByName(connectedHost); // numeric: no lookup
                String found = null;
                for (java.net.InetAddress a : java.net.InetAddress.getAllByName(host)) {
                    if (a.equals(server)) found = base(connectedHost);
                }
                if (found == null) throw new SecurityException("origin host " + host + " isn't this server's address and isn't on the allowlist");
                base.complete(found);
            } catch (IOException | RuntimeException e) {
                base.completeExceptionally(e);
            }
        }
        base();
    }

    /**
     * The checked base, waiting (interruptibly, at most 30 s) for {@link #authorize} if the host is a name: requests
     * never look a name up themselves. Its refusal, if it was refused.
     */
    private String base() throws IOException {
        try {
            return base.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IOException("origin host " + host + " not checked yet");
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            if (e.getCause() instanceof RuntimeException r) throw r;
            throw new IOException(e.getCause());
        }
    }

    /** A fresh token from the server (TOKEN); used from the next request on. Refused if malformed. */
    public void setToken(String fresh) {
        if (!TOKEN.matcher(fresh).matches()) throw new SecurityException("bad token");
        token = fresh;
    }

    /** The URL of one segment (visible for tests). */
    public URI uri(String rendition, long fileIndex) throws IOException {
        if (!RENDITION.matcher(rendition).matches()) throw new SecurityException("bad rendition");
        if (fileIndex < 0) throw new IllegalArgumentException("negative segment");
        return URI.create(base() + "/" + rendition + "/" + fileIndex + ".ivf?t=" + token);
    }

    @Override
    public FrameStream open(String rendition, long index, long fileIndex) throws IOException {
        HttpRequest req = HttpRequest.newBuilder(uri(rendition, fileIndex)).timeout(Duration.ofSeconds(10)).GET().build();
        boolean handedOn = false; // the open-request permit goes with the body once a reader has it
        try {
            if (!OPEN.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS)) throw new Busy(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        try {
            REQUESTS.take(1);
            RATE.take(HEADER_ALLOWANCE); // charged whatever happens next
            HttpResponse<InputStream> r = CLIENT.send(req, HttpResponse.BodyHandlers.ofInputStream());
            boolean bodyHandedOn = false; // else the response is closed on the way out, whatever ends this (an interrupt too)
            try {
                FrameStream stream = response(r, fileIndex);
                bodyHandedOn = true;
                handedOn = true;
                return stream;
            } finally {
                if (!bodyHandedOn) {
                    try {
                        r.body().close();
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            if (!handedOn) OPEN.release();
        }
    }

    /**
     * Checks and charges a response; its body unread unless it is a segment. On a throw (an interrupt while charging
     * too) closing the body and freeing the request's permit are the caller's; once returned, the stream's.
     */
    private FrameStream response(HttpResponse<InputStream> r, long fileIndex) throws IOException, InterruptedException {
        RATE.take(Math.max(0, headerBytes(r) - HEADER_ALLOWANCE));
        // busy (503), or over this player's rate (429): wait as long as it asks (1-10 s), never counted as a failure
        if (r.statusCode() == 503 || r.statusCode() == 429) {
            long s = r.headers().firstValue("Retry-After").map(v -> {
                try {
                    return Long.parseLong(v.trim());
                } catch (NumberFormatException e) {
                    return 1L;
                }
            }).orElse(1L);
            throw new Busy(Math.max(1, Math.min(10, s)) * 1000);
        }
        if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode() + " for segment " + fileIndex);
        long length = r.headers().firstValueAsLong("Content-Length").orElse(-1);
        boolean chunked = r.headers().allValues("Transfer-Encoding").stream().anyMatch(v -> !v.isBlank());
        if (chunked || length <= 32 || length > VideoMessage.MAX_SEGMENT) {
            throw new IOException("segment " + fileIndex + " without a Content-Length of 33 to " + VideoMessage.MAX_SEGMENT
                    + " bytes" + (chunked ? " (chunked)" : ""));
        }
        RATE.take(length); // the whole body, before any of it is read
        // a bad IVF header throws before the stream is anyone's: the caller closes the body and frees the permit
        return new IvfReader(new CappedStream(r.body(), length));
    }

    /** About what the status line and headers took on the wire. */
    private static long headerBytes(HttpResponse<?> r) {
        long n = 32;
        for (var e : r.headers().map().entrySet()) for (String v : e.getValue()) n += e.getKey().length() + v.length() + 4;
        return n;
    }

    /**
     * Reads at most {@code length} bytes (charged already), and closes the body (which ends the blocked read with an
     * exception) when a read waits more than {@link #STALL_MS}.
     */
    private static final class CappedStream extends InputStream {
        private final InputStream in;
        private final long length;
        private long n;
        private volatile boolean stalled;
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

        CappedStream(InputStream in, long length) {
            this.in = in;
            this.length = length;
        }

        private <T> T guarded(java.util.concurrent.Callable<T> read) throws IOException {
            if (stalled) throw stalledError(null);
            var timer = WATCHDOG.schedule(() -> {
                stalled = true;
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }, STALL_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            try {
                T result = read.call();
                if (stalled) throw stalledError(null); // the close may end the read quietly
                return result;
            } catch (IOException | RuntimeException e) {
                if (stalled) throw stalledError(e);
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            } finally {
                timer.cancel(false);
            }
        }

        private IOException stalledError(Exception cause) {
            return new IOException("segment stalled for " + STALL_MS + " ms", cause);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            java.util.Objects.checkFromIndexSize(off, len, b.length); // InputStream's contract: a bad range throws
            if (len == 0) return 0; // nothing asked: not EOF, and nothing to wait for
            if (n >= length) return -1; // never past what was charged
            int want = (int) Math.min(len, length - n);
            int k = guarded(() -> in.read(b, off, want));
            if (k > 0) n += k;
            return k;
        }

        @Override
        public void close() throws IOException {
            try {
                in.close();
            } finally {
                if (closed.compareAndSet(false, true)) OPEN.release(); // the request's permit, once
            }
        }
    }
}
