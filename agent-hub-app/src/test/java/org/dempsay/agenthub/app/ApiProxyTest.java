package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;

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
