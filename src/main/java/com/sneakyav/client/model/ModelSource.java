package com.sneakyav.client.model;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Where a server says its models can be downloaded: the host of LoM's resource packs over HTTPS, or one the player
 * allows ({@code sneakyav.allowedHosts}), and nowhere else. A file's address is that place and its hash, so there is
 * nothing else a server could make a player fetch, and what comes is only used if it has that hash.
 */
final class ModelSource {
    private static final String HOST = "resourcepack.rawb.tv";
    /** The largest of LoM's models takes a third of it. */
    static final int MAX_BYTES = 16 << 20;
    private static final int SECONDS = 60;
    /** So many failures in a row, each a host that doesn't answer, and it isn't asked again. */
    private static final int GIVE_UP = 3;

    /** Made when there is something to download. */
    private static final class Client {
        static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    }

    private final String base;
    private final AtomicInteger failures = new AtomicInteger();

    private ModelSource(String base) {
        this.base = base;
    }

    /** Null if nothing may be downloaded from {@code url}. */
    static ModelSource of(String url, Set<String> allowed) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String host = uri.getHost(), path = uri.getRawPath();
        if (host == null || path == null || !path.matches("(/[A-Za-z0-9._-]+)*/") || path.contains("/.")
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) return null;
        boolean chosen = allowed.contains(host.toLowerCase(Locale.ROOT));
        boolean ours = host.equalsIgnoreCase(HOST) && uri.getPort() == -1;
        return "https".equals(uri.getScheme()) && (ours || chosen) || "http".equals(uri.getScheme()) && chosen ? new ModelSource(url) : null;
    }

    boolean same(ModelSource other) {
        return other != null && other.base.equals(base);
    }

    boolean usable() {
        return failures.get() < GIVE_UP;
    }

    /** The file, not yet checked, or an exception. */
    CompletableFuture<byte[]> get(String hash) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + hash)).timeout(Duration.ofSeconds(SECONDS)).build();
        var limited = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_BYTES);
        CompletableFuture<HttpResponse<byte[]>> answer = Client.HTTP.sendAsync(request, limited);
        // the request's own time limit ends with the headers
        return answer.orTimeout(SECONDS, TimeUnit.SECONDS).handle((response, failed) -> {
            if (failed != null) {
                answer.cancel(true);
                failures.incrementAndGet();
                throw new java.util.concurrent.CompletionException(failed);
            }
            failures.set(0);
            if (response.statusCode() != 200) throw new java.util.concurrent.CompletionException(new IOException("HTTP " + response.statusCode()));
            return response.body();
        });
    }
}
