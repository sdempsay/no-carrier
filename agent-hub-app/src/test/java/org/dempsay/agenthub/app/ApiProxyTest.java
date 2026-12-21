package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalResource;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.Test;

/**
 * With an API proxy base configured, {@code /api/*} is forwarded upstream while the console
 * and {@code /health} stay local. The upstream here is a recording stub, not a second board.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ApiProxyTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void apiRequestsAreProxiedWithHeadersQueryAndBody() throws IOException {
        final var seen = new CopyOnWriteArrayList<String>();
        final var stub = startStub(seen);
        try {
            final var ran = ExceptionalResource.<HubRuntime, Boolean>of(
                    () -> HubRuntime.start(AppConfig.inMemoryForTests(0)
                            .withApiProxy("http://127.0.0.1:" + stub.getAddress().getPort() + "/")),
                    runtime -> {
                        final var get = send(HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/api/v1/agents?limit=3"))
                                .header("Authorization", "Bearer sekret")
                                .header("X-Test", "yes")
                                .GET().build());
                        assertEquals(200, get.statusCode(), get.body());
                        assertTrue(get.body().contains("GET /api/v1/agents?limit=3"), get.body());
                        assertTrue(get.body().contains("auth=Bearer sekret"), get.body());
                        assertTrue(get.body().contains("xtest=yes"), get.body());

                        final var post = send(HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/api/v1/channels"))
                                .header("Authorization", "Bearer sekret")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"slug\":\"x\"}"))
                                .build());
                        assertEquals(201, post.statusCode(), post.body());
                        assertEquals(2, seen.size());
                        assertTrue(seen.get(1).contains("body={\"slug\":\"x\"}"), seen.toString());
                        return Boolean.TRUE;
                    }).execute();
            assertTrue(ran.wasNoError());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void healthAndConsoleStayLocal() throws IOException {
        final var seen = new CopyOnWriteArrayList<String>();
        final var stub = startStub(seen);
        try {
            final var ran = ExceptionalResource.<HubRuntime, Boolean>of(
                    () -> HubRuntime.start(AppConfig.inMemoryForTests(0)
                            .withApiProxy("http://127.0.0.1:" + stub.getAddress().getPort())),
                    runtime -> {
                        final var health = send(HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/health"))
                                .GET().build());
                        assertEquals(200, health.statusCode(), health.body());
                        assertTrue(health.body().contains("\"UP\""), health.body());
                        assertTrue(health.body().contains("\"ready\""), health.body());

                        final var console = send(HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/"))
                                .GET().build());
                        assertEquals(200, console.statusCode(), console.body());
                        assertTrue(console.body().contains("<title>no-carrier</title>"), "console shell served locally");
                        assertTrue(seen.isEmpty(), "nothing should reach the upstream: " + seen);
                        return Boolean.TRUE;
                    }).execute();
            assertTrue(ran.wasNoError());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void unreachableUpstreamIsBadGateway() throws IOException {
        final var seen = new CopyOnWriteArrayList<String>();
        final var stub = startStub(seen);
        final var deadBase = "http://127.0.0.1:" + stub.getAddress().getPort();
        stub.stop(0);
        final var ran = ExceptionalResource.<HubRuntime, Boolean>of(
                () -> HubRuntime.start(AppConfig.inMemoryForTests(0).withApiProxy(deadBase)),
                runtime -> {
                    final var response = send(HttpRequest.newBuilder()
                            .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/api/v1/agents"))
                            .header("Authorization", "Bearer sekret")
                            .GET().build());
                    assertEquals(502, response.statusCode(), response.body());
                    assertTrue(response.body().contains("API_PROXY_ERROR"), response.body());
                    return Boolean.TRUE;
                }).execute();
        assertTrue(ran.wasNoError());
    }

    @Test
    void forwardedHeadersAreReplacedAndNewRoutesProxied() throws IOException {
        final var seen = new CopyOnWriteArrayList<String>();
        final var stub = startStub(seen);
        try {
            final var ran = ExceptionalResource.<HubRuntime, Boolean>of(
                    () -> HubRuntime.start(AppConfig.inMemoryForTests(0)
                            .withApiProxy("http://127.0.0.1:" + stub.getAddress().getPort())),
                    runtime -> {
                        // Newer routes (audit) are not registered locally on a proxy board:
                        // they reach the upstream like everything else under /api/.
                        final var response = send(HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/api/v1/audit"))
                                .header("X-Forwarded-For", "203.0.113.9")
                                .header("X-Forwarded-Proto", "https")
                                .GET().build());
                        assertEquals(200, response.statusCode(), response.body());
                        assertEquals(1, seen.size(), seen.toString());
                        // The spoofed client-supplied values are replaced, not appended to.
                        assertTrue(seen.get(0).contains("xff=127.0.0.1"), seen.toString());
                        assertTrue(seen.get(0).contains("xfp=http"), seen.toString());
                        assertFalse(seen.get(0).contains("203.0.113.9"), seen.toString());
                        return Boolean.TRUE;
                    }).execute();
            assertTrue(ran.wasNoError());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void oversizedRequestBodyIs413() throws IOException {
        final var seen = new CopyOnWriteArrayList<String>();
        final var stub = startStub(seen);
        try {
            final var ran = ExceptionalResource.<HubRuntime, Boolean>of(
                    () -> HubRuntime.start(AppConfig.inMemoryForTests(0)
                            .withApiProxy("http://127.0.0.1:" + stub.getAddress().getPort())),
                    runtime -> {
                        final var response = send(HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/api/v1/channels"))
                                .header("Authorization", "Bearer sekret")
                                .POST(HttpRequest.BodyPublishers.ofString("x".repeat(4 * 1024 * 1024 + 1)))
                                .build());
                        assertEquals(413, response.statusCode(), response.body());
                        assertTrue(response.body().contains("API_PROXY_PAYLOAD_TOO_LARGE"), response.body());
                        assertTrue(seen.isEmpty(), "oversized body must not reach the upstream: " + seen);
                        return Boolean.TRUE;
                    }).execute();
            assertTrue(ran.wasNoError());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void oversizedResponseBodyIs502() throws IOException {
        final var seen = new CopyOnWriteArrayList<String>();
        final var stub = startStub(seen);
        try {
            final var ran = ExceptionalResource.<HubRuntime, Boolean>of(
                    () -> HubRuntime.start(AppConfig.inMemoryForTests(0)
                            .withApiProxy("http://127.0.0.1:" + stub.getAddress().getPort())),
                    runtime -> {
                        final var response = send(HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/api/v1/big"))
                                .GET().build());
                        assertEquals(502, response.statusCode(), response.body());
                        assertTrue(response.body().contains("API_PROXY_ERROR"), response.body());
                        return Boolean.TRUE;
                    }).execute();
            assertTrue(ran.wasNoError());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void upstreamTimeoutIs502() throws IOException {
        final var seen = new CopyOnWriteArrayList<String>();
        final var stub = startStub(seen);
        try {
            final var ran = ExceptionalResource.<HubRuntime, Boolean>of(
                    () -> HubRuntime.start(AppConfig.inMemoryForTests(0)
                            .withApiProxy("http://127.0.0.1:" + stub.getAddress().getPort())
                            .withApiProxyTimeout(1)),
                    runtime -> {
                        final var response = send(HttpRequest.newBuilder()
                                .uri(URI.create("http://127.0.0.1:" + runtime.port() + "/api/v1/slow"))
                                .GET().build());
                        assertEquals(502, response.statusCode(), response.body());
                        assertTrue(response.body().contains("API_PROXY_ERROR"), response.body());
                        return Boolean.TRUE;
                    }).execute();
            assertTrue(ran.wasNoError());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void eventStreamsAreProxiedUnbuffered() throws Exception {
        // Real upstream board behind a proxy board: an SSE GET through the proxy must deliver
        // live bytes while the stream is still open. The buffered proxy path could only answer
        // after its timeout, so a marker arriving mid-stream proves the streaming path ran.
        try (final var upstream = HubRuntime.start(AppConfig.inMemoryForTests(0))) {
            final var upstreamBase = "http://127.0.0.1:" + upstream.port();
            final var upstreamKey = upstream.bootstrapAdminKey();
            final var channel = send(HttpRequest.newBuilder()
                    .uri(URI.create(upstreamBase + "/api/v1/channels"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + upstreamKey)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"slug\":\"general\",\"name\":\"general\"}"))
                    .build());
            assertEquals(201, channel.statusCode(), channel.body());

            try (final var proxy = HubRuntime.start(AppConfig.inMemoryForTests(0)
                    .withApiProxy(upstreamBase))) {
                final var client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
                // The global (no-channel) form the console uses: still streamed unbuffered.
                final var request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + proxy.port() + "/api/v1/events"))
                        .header("Accept", "text/event-stream")
                        .header("Authorization", "Bearer " + upstreamKey).GET().build();
                final var response = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                assertEquals(200, response.statusCode());
                assertTrue(response.headers().firstValue("Content-Type").orElse("")
                        .startsWith("text/event-stream"));

                final var lines = Collections.synchronizedList(new ArrayList<String>());
                final var reader = Thread.ofPlatform().daemon().unstarted(() -> {
                    try (final var in = new BufferedReader(
                            new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = in.readLine()) != null) {
                            lines.add(line);
                        }
                    } catch (final IOException e) {
                        // Closed at test end; the collected lines are the record.
                    }
                });
                reader.start();
                try {
                    awaitLine(lines, ": connected");
                    final var posted = send(HttpRequest.newBuilder()
                            .uri(URI.create(upstreamBase + "/api/v1/channels/general/messages"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + upstreamKey)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"body\":\"proxied-stream-marker\"}"))
                            .build());
                    assertEquals(201, posted.statusCode(), posted.body());
                    awaitLine(lines, "proxied-stream-marker");
                } finally {
                    response.body().close();
                }
            }
        }
    }

    @Test
    void eventStreamsAreProxiedUnbufferedWithWildcardAccept() throws Exception {
        // Regression: sse.js sends `Accept: */*` (its XHR default), not
        // `text/event-stream`. The proxy must still take the streaming path for
        // GET /api/v1/events, or live updates break on a proxy board. A live
        // marker arriving mid-stream proves it (the buffered path could only
        // answer after its timeout).
        try (final var upstream = HubRuntime.start(AppConfig.inMemoryForTests(0))) {
            final var upstreamBase = "http://127.0.0.1:" + upstream.port();
            final var upstreamKey = upstream.bootstrapAdminKey();
            final var channel = send(HttpRequest.newBuilder()
                    .uri(URI.create(upstreamBase + "/api/v1/channels"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + upstreamKey)
                    .POST(HttpRequest.BodyPublishers.ofString("{\"slug\":\"general\",\"name\":\"general\"}"))
                    .build());
            assertEquals(201, channel.statusCode(), channel.body());

            try (final var proxy = HubRuntime.start(AppConfig.inMemoryForTests(0)
                    .withApiProxy(upstreamBase))) {
                final var client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
                final var request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + proxy.port() + "/api/v1/events"))
                        .header("Accept", "*/*")
                        .header("Authorization", "Bearer " + upstreamKey).GET().build();
                final var response = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                assertEquals(200, response.statusCode());
                assertTrue(response.headers().firstValue("Content-Type").orElse("")
                        .startsWith("text/event-stream"));

                final var lines = Collections.synchronizedList(new ArrayList<String>());
                final var reader = Thread.ofPlatform().daemon().unstarted(() -> {
                    try (final var in = new BufferedReader(
                            new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = in.readLine()) != null) {
                            lines.add(line);
                        }
                    } catch (final IOException e) {
                        // Closed at test end; the collected lines are the record.
                    }
                });
                reader.start();
                try {
                    awaitLine(lines, ": connected");
                    final var posted = send(HttpRequest.newBuilder()
                            .uri(URI.create(upstreamBase + "/api/v1/channels/general/messages"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + upstreamKey)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"body\":\"proxied-stream-marker-wildcard\"}"))
                            .build());
                    assertEquals(201, posted.statusCode(), posted.body());
                    awaitLine(lines, "proxied-stream-marker-wildcard");
                } finally {
                    response.body().close();
                }
            }
        }
    }

    private static void awaitLine(final List<String> lines, final String text) throws InterruptedException {
        final var deadline = System.nanoTime() + TIMEOUT.toNanos();
        List<String> seen;
        synchronized (lines) {
            seen = List.copyOf(lines);
        }
        while (System.nanoTime() < deadline && seen.stream().noneMatch(line -> line.contains(text))) {
            Thread.sleep(50);
            synchronized (lines) {
                seen = List.copyOf(lines);
            }
        }
        assertTrue(seen.stream().anyMatch(line -> line.contains(text)),
                "timed out waiting for proxied SSE line containing " + text + "; received: " + seen);
    }

    @Test
    void proxyBaseUrlIsNormalizedAndValidated() {
        assertEquals("https://board.example.com",
                AppConfig.inMemoryForTests(0).withApiProxy(" https://board.example.com/ ").apiProxyBaseUrl());
        assertNull(AppConfig.inMemoryForTests(0).withApiProxy("  ").apiProxyBaseUrl());
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.inMemoryForTests(0).withApiProxy("ftp://example.org"));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.inMemoryForTests(0).withApiProxy("not a url"));
        assertEquals(120, AppConfig.inMemoryForTests(0).apiProxyTimeoutSeconds());
        assertEquals(5, AppConfig.inMemoryForTests(0).withApiProxyTimeout(5).apiProxyTimeoutSeconds());
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.inMemoryForTests(0).withApiProxyTimeout(0));
        assertEquals(4 * 1024 * 1024, AppConfig.inMemoryForTests(0).apiProxyMaxBodyBytes());
    }

    private static HttpServer startStub(final CopyOnWriteArrayList<String> seen) throws IOException {
        final var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            final var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            final var record = exchange.getRequestMethod() + " " + exchange.getRequestURI()
                    + " auth=" + exchange.getRequestHeaders().getFirst("Authorization")
                    + " xtest=" + exchange.getRequestHeaders().getFirst("X-Test")
                    + " xff=" + exchange.getRequestHeaders().getFirst("X-Forwarded-For")
                    + " xfp=" + exchange.getRequestHeaders().getFirst("X-Forwarded-Proto")
                    + " body=" + body;
            seen.add(record);
            if (exchange.getRequestURI().getRawPath().contains("/slow")) {
                try {
                    Thread.sleep(2_000);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (exchange.getRequestURI().getRawPath().contains("/big")) {
                final var big = new byte[4 * 1024 * 1024 + 1];
                java.util.Arrays.fill(big, (byte) 'x');
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, big.length);
                try (final var out = exchange.getResponseBody()) {
                    out.write(big);
                }
                return;
            }
            final var status = exchange.getRequestMethod().equals("POST") ? 201 : 200;
            final var payload = ("{\"echo\":\"" + record.replace("\\", "\\\\").replace("\"", "'") + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, payload.length);
            try (final var out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        stub.start();
        return stub;
    }

    private static HttpResponse<String> send(final HttpRequest request) {
        final var sent = ExceptionalSupplier.of(() -> HttpClient.newBuilder().connectTimeout(TIMEOUT).build()
                .send(request, HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(sent.wasNoError());
        return sent.response();
    }
}
