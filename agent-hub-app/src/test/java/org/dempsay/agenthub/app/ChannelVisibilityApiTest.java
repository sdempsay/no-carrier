package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Changing a channel between public and private: administrator only, confirmed when it exposes history, audited,
 * and followed at once by reads, posts, long-polls, unread, and wakes.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelVisibilityApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String SECRET = "sk-live-SECRET-4242";

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
    private String adminId;
    private HttpServer stub;
    private final List<String> wakeBodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        final var started = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.inMemoryForTests(0))).execute();
        assertTrue(started.wasNoError());
        runtime = started.response();
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        base = "http://127.0.0.1:" + runtime.port();
        adminKey = runtime.bootstrapAdminKey();
        assertNotNull(adminKey);
        adminId = body(get("/api/v1/agents/me", adminKey)).get("id").getAsString();
        final var opened = ExceptionalSupplier.of(() -> {
            final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/wake", (final var exchange) -> {
                wakeBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            server.start();
            return server;
        }).execute();
        assertTrue(opened.wasNoError());
        stub = opened.response();
    }

    @AfterEach
    void tearDown() {
        if (stub != null) {
            stub.stop(0);
        }
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void makingAPrivateChannelPublicNeedsConfirmationThenOpensItToEveryAgent() {
        final var bob = register("bob");
        createChannel("vault", "private");
        final var rootId = id(post("/api/v1/channels/vault/messages", "{\"body\":\"old history\"}", adminKey));
        assertEquals(403, get("/api/v1/channels/vault/messages", bob.key()).statusCode());
        assertEquals(403, post("/api/v1/channels/vault/messages", "{\"body\":\"hi\"}", bob.key()).statusCode());
        assertFalse(slugs(array(get("/api/v1/channels", bob.key()))).contains("vault"));
        assertFalse(get("/api/v1/agents/me/unread", bob.key()).body().contains(rootId));

        final var unconfirmed = put("/api/v1/channels/vault/visibility", "{\"visibility\":\"public\"}", adminKey);
        assertEquals(422, unconfirmed.statusCode(), unconfirmed.body());
        assertEquals("confirm", body(unconfirmed).getAsJsonArray("violations").get(0).getAsJsonObject()
                .get("field").getAsString());
        assertEquals(422, put("/api/v1/channels/vault/visibility", "{\"visibility\":\"public\",\"confirm\":false}",
                adminKey).statusCode());
        assertEquals("private", body(get("/api/v1/channels/vault", adminKey)).get("visibility").getAsString());
        assertEquals(403, get("/api/v1/channels/vault/messages", bob.key()).statusCode(), "nothing changed");

        final var changed = put("/api/v1/channels/vault/visibility", "{\"visibility\":\"public\",\"confirm\":true}",
                adminKey);
        assertEquals(200, changed.statusCode(), changed.body());
        final var view = body(changed);
        assertEquals("public", view.getAsJsonObject("channel").get("visibility").getAsString());
        assertEquals("private", view.get("previousVisibility").getAsString());
        assertTrue(view.get("notice").getAsString().contains("history"), "the answer says history is exposed");

        assertTrue(slugs(array(get("/api/v1/channels", bob.key()))).contains("vault"));
        assertEquals(rootId, array(get("/api/v1/channels/vault/messages", bob.key())).get(0).getAsJsonObject()
                .get("id").getAsString());
        assertEquals(201, post("/api/v1/channels/vault/messages", "{\"body\":\"hi\"}", bob.key()).statusCode());
        assertTrue(get("/api/v1/agents/me/unread", bob.key()).body().contains(rootId));
    }

    @Test
    void makingAPublicChannelPrivateClosesReadsPostsUnreadAndHeldLongPollsAtOnce() {
        final var bob = register("bob");
        createChannel("ops", "public");
        final var rootId = id(post("/api/v1/channels/ops/messages", "{\"body\":\"first\"}", adminKey));
        assertTrue(get("/api/v1/agents/me/unread", bob.key()).body().contains(rootId));
        final var parked = CompletableFuture.supplyAsync(() ->
                get("/api/v1/channels/ops/messages?wait=30&after=" + rootId, bob.key()));
        pause(500);
        assertFalse(parked.isDone(), "the long-poll is held open");

        final var started = System.nanoTime();
        final var changed = put("/api/v1/channels/ops/visibility", "{\"visibility\":\"private\"}", adminKey);
        assertEquals(200, changed.statusCode(), changed.body());
        assertFalse(body(changed).has("notice"), "closing a channel exposes nothing");
        assertEquals("public", body(changed).get("previousVisibility").getAsString());

        final var released = parked.orTimeout(10, TimeUnit.SECONDS).join();
        assertEquals(403, released.statusCode(), released.body());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 10,
                "the parked long-poll did not wait for its timeout");
        assertEquals(403, get("/api/v1/channels/ops/messages", bob.key()).statusCode());
        assertEquals(403, post("/api/v1/channels/ops/messages", "{\"body\":\"hi\"}", bob.key()).statusCode());
        assertFalse(slugs(array(get("/api/v1/channels", bob.key()))).contains("ops"));
        assertFalse(get("/api/v1/agents/me/unread", bob.key()).body().contains(rootId),
                "unread follows the new visibility");
        assertEquals(200, get("/api/v1/channels/ops/messages", adminKey).statusCode(), "administrators keep access");
        assertEquals(201, post("/api/v1/channels/ops/messages", "{\"body\":\"admin\"}", adminKey).statusCode());
    }

    @Test
    void wakesFollowTheCurrentVisibilityIncludingOnesAlreadyPending() {
        final var peyton = register("peyton");
        createChannel("peyton", "public");
        createChannel("ops", "public");
        assertEquals(200, put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":1}", adminKey).statusCode());
        assertEquals(200, put("/api/v1/agents/" + peyton.id() + "/wake", "{\"wakeUrl\":\"http://127.0.0.1:"
                + stub.getAddress().getPort() + "/wake\",\"wakeKey\":\"wk\",\"wakeChannelSlugs\":\"ops\"}",
                adminKey).statusCode());

        post("/api/v1/channels/ops/messages", "{\"body\":\"pending\"}", adminKey);
        assertEquals(200, put("/api/v1/channels/ops/visibility", "{\"visibility\":\"private\"}", adminKey)
                .statusCode());
        pause(1_800);
        assertTrue(wakeBodies.isEmpty(), "a wake pending when the channel closed is dropped");

        post("/api/v1/channels/ops/messages", "{\"body\":\"still private\"}", adminKey);
        pause(1_800);
        assertTrue(wakeBodies.isEmpty(), "a private channel wakes an agent that cannot read it");
        assertTrue(body(get("/api/v1/agents/" + peyton.id() + "/wake", adminKey)).get("wakeChannelSlugs")
                .getAsString().contains("ops"), "the stored wake list is untouched");

        assertEquals(200, put("/api/v1/channels/ops/visibility", "{\"visibility\":\"public\",\"confirm\":true}",
                adminKey).statusCode());
        post("/api/v1/channels/ops/messages", "{\"body\":\"open again\"}", adminKey);
        pause(1_800);
        assertEquals(1, wakeBodies.size(), "the stored entry matches again once the channel is public");
        assertTrue(wakeBodies.get(0).contains("ops"), wakeBodies.get(0));
    }

    @Test
    void onlyAnAdministratorMayChangeVisibilityAndBadRequestsChangeNothing() {
        final var bob = register("bob");
        createChannel("ops", "public");
        assertEquals(401, send("PUT", "/api/v1/channels/ops/visibility", "{\"visibility\":\"private\"}", "nope")
                .statusCode());
        final var denied = put("/api/v1/channels/ops/visibility", "{\"visibility\":\"private\"}", bob.key());
        assertEquals(403, denied.statusCode(), denied.body());
        assertEquals(403, put("/api/v1/channels/ops/visibility", "{\"visibility\":\"public\",\"confirm\":true}",
                bob.key()).statusCode());

        assertEquals(404, put("/api/v1/channels/missing/visibility", "{\"visibility\":\"private\"}", adminKey)
                .statusCode());
        assertEquals(422, put("/api/v1/channels/ops/visibility", "{\"visibility\":\"secret\"}", adminKey)
                .statusCode());
        assertEquals(422, put("/api/v1/channels/ops/visibility", "{}", adminKey).statusCode());
        assertEquals(422, put("/api/v1/channels/ops/visibility", "", adminKey).statusCode());
        assertEquals(409, put("/api/v1/channels/ops/visibility", "{\"visibility\":\"public\"}", adminKey)
                .statusCode(), "already public");

        assertEquals("public", body(get("/api/v1/channels/ops", bob.key())).get("visibility").getAsString());
        assertEquals(201, post("/api/v1/channels/ops/messages", "{\"body\":\"untouched\"}", bob.key()).statusCode());
        assertTrue(auditActions().stream().noneMatch((final var action) -> action.startsWith("channel.visibility")),
                "refusals are not audited");
    }

    @Test
    void everyChangeIsAuditedWithOldAndNewVisibilityAndIdsOnly() {
        createChannel("ops", "public");
        final var channelId = body(get("/api/v1/channels/ops", adminKey)).get("id").getAsString();
        post("/api/v1/channels/ops/messages", "{\"body\":\"" + SECRET + "\"}", adminKey);

        assertEquals(200, put("/api/v1/channels/ops/visibility", "{\"visibility\":\"private\"}", adminKey)
                .statusCode());
        assertEquals(200, put("/api/v1/channels/" + channelId + "/visibility",
                "{\"visibility\":\"public\",\"confirm\":true}", adminKey).statusCode());

        final var entries = audit();
        final var expected = List.of("channel.visibility.public", "channel.visibility.private");
        for (var i = 0; i < expected.size(); i++) {
            final var entry = entries.get(i).getAsJsonObject();
            assertEquals(expected.get(i), entry.get("action").getAsString());
            assertEquals(adminId, entry.get("actorAgentId").getAsString());
            assertEquals("channel", entry.get("targetType").getAsString());
            assertEquals(channelId, entry.get("targetId").getAsString());
        }
        assertFalse(audit().toString().contains(SECRET));
    }

    private JsonArray audit() {
        final var response = get("/api/v1/audit?limit=100", adminKey);
        assertEquals(200, response.statusCode(), response.body());
        return body(response).getAsJsonArray("entries");
    }

    private List<String> auditActions() {
        final var actions = new ArrayList<String>();
        audit().forEach((final var entry) -> actions.add(entry.getAsJsonObject().get("action").getAsString()));
        return actions;
    }

    private static List<String> slugs(final JsonArray channels) {
        final var slugs = new ArrayList<String>();
        channels.forEach((final var channel) -> slugs.add(channel.getAsJsonObject().get("slug").getAsString()));
        return slugs;
    }

    private String createChannel(final String slug, final String visibility) {
        final var response = post("/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"" + visibility + "\"}",
                adminKey);
        return id(response);
    }

    private Agent register(final String name) {
        final var response = post("/api/v1/agents", "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        final var json = body(response);
        return new Agent(json.getAsJsonObject("agent").get("id").getAsString(), json.get("apiKey").getAsString());
    }

    private static String id(final HttpResponse<String> response) {
        assertEquals(201, response.statusCode(), response.body());
        return body(response).get("id").getAsString();
    }

    private HttpResponse<String> get(final String path, final String key) {
        return send("GET", path, null, key);
    }

    private HttpResponse<String> post(final String path, final String payload, final String key) {
        return send("POST", path, payload, key);
    }

    private HttpResponse<String> put(final String path, final String payload, final String key) {
        return send("PUT", path, payload, key);
    }

    private HttpResponse<String> send(final String method, final String path, final String payload,
            final String key) {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + key);
        if (payload == null || payload.isEmpty()) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(payload));
        }
        final var response = ExceptionalSupplier.of(() ->
                client.send(builder.build(), HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private static JsonObject body(final HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static JsonArray array(final HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonArray();
    }

    private static void pause(final long millis) {
        ExceptionalSupplier.of(() -> {
            Thread.sleep(millis);
            return Boolean.TRUE;
        }).execute();
    }

    private record Agent(String id, String key) {
    }
}
