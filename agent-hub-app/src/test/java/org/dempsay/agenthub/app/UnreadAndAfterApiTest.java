package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalResource;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HTTP contract tests for incremental {@code after} forms (R1), server-side per-agent
 * read cursors (R2), and one-call unread sweeps (R5).
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class UnreadAndAfterApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;

    @BeforeEach
    void setUp() {
        final var started = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.inMemoryForTests(0))).execute();
        assertTrue(started.wasNoError());
        runtime = started.response();
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        base = "http://127.0.0.1:" + runtime.port();
        adminKey = runtime.bootstrapAdminKey();
        assertNotNull(adminKey);
    }

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void channelAfterSupportsCursorMessageIdAndTimestampAndRejectsInvalidValues() {
        createChannel("general", "public");
        createChannel("other", "public");
        final var alice = register("alice");

        final var m1 = postMessage("general", "one", adminKey);
        pause(20);
        final var m2 = postMessage("general", "two", adminKey);
        final var otherMsg = postMessage("other", "in other", adminKey);

        final var byCursor = array(get("/api/v1/channels/general/messages?after=" + encode(m1.cursor()), alice.key()));
        assertEquals(1, byCursor.size());
        assertEquals(m2.id(), byCursor.get(0).getAsJsonObject().get("id").getAsString());

        final var byId = array(get("/api/v1/channels/general/messages?after=" + encode(m1.id()), alice.key()));
        assertEquals(1, byId.size());
        assertEquals(m2.id(), byId.get(0).getAsJsonObject().get("id").getAsString());

        final var beforeBoth = Instant.parse(m1.createdAt()).minusSeconds(1).toString();
        final var byTimestamp = array(get("/api/v1/channels/general/messages?after=" + encode(beforeBoth), alice.key()));
        assertEquals(2, byTimestamp.size());

        // RFC 3339 numeric offset (+00:00) is accepted.
        final var byOffset = array(get(
                "/api/v1/channels/general/messages?after=" + encode("2020-01-01T00:00:00+00:00"), alice.key()));
        assertEquals(2, byOffset.size());

        // Forward pagination with limit < unread count returns oldest unread page first so nothing is skipped.
        final var m3 = postMessage("general", "three", adminKey);
        final var m4 = postMessage("general", "four", adminKey);
        final var page1 = array(get(
                "/api/v1/channels/general/messages?after=" + encode(m1.cursor()) + "&limit=2", alice.key()));
        assertEquals(2, page1.size());
        assertEquals(m3.id(), page1.get(0).getAsJsonObject().get("id").getAsString());
        assertEquals(m2.id(), page1.get(1).getAsJsonObject().get("id").getAsString());
        final var page2 = array(get(
                "/api/v1/channels/general/messages?after="
                        + encode(page1.get(0).getAsJsonObject().get("cursor").getAsString()) + "&limit=2",
                alice.key()));
        assertEquals(1, page2.size());
        assertEquals(m4.id(), page2.get(0).getAsJsonObject().get("id").getAsString());

        // Unknown UUID, wrong-channel UUID, and malformed token must fail with 422.
        assertEquals(422, get("/api/v1/channels/general/messages?after=" + UUID.randomUUID(), alice.key()).statusCode());
        assertEquals(422, get("/api/v1/channels/general/messages?after=" + otherMsg.id(), alice.key()).statusCode());
        assertEquals(422, get("/api/v1/channels/general/messages?after=not-valid", alice.key()).statusCode());
    }

    @Test
    void unreadAndMarkReadRoundTripIsolatesAgentsAndRespectsPrivateChannels() {
        createChannel("general", "public");
        createChannel("heed", "public");
        createChannel("secret", "private");
        final var alice = register("alice");
        final var bob = register("bob");

        final var g1 = postMessage("general", "g1", adminKey);
        final var g2 = postMessage("general", "g2", adminKey);
        final var h1 = postMessage("heed", "h1", adminKey);
        final var secretMsg = postMessage("secret", "classified", adminKey);

        // Non-admin probing a private-channel message UUID via unread?after= gets 422 (no oracle).
        assertEquals(422, get("/api/v1/agents/me/unread?after=" + secretMsg.id(), alice.key()).statusCode());

        // Passing both all=true and channel is rejected with 422.
        assertEquals(422, post("/api/v1/agents/me/mark_read",
                "{\"all\":true,\"channel\":\"general\"}", alice.key()).statusCode());

        // Alice sees only public channels; reading unread never auto-advances cursors.
        final var unread1 = getJson("/api/v1/agents/me/unread", alice.key());
        assertEquals(3, unread1.get("totalUnread").getAsInt());
        assertEquals(2, unread1.getAsJsonArray("channels").size());
        assertFalse(unread1.toString().contains("classified"));

        final var unread2 = getJson("/api/v1/agents/me/unread", alice.key());
        assertEquals(3, unread2.get("totalUnread").getAsInt());

        // Non-admin cannot mark a private channel read.
        final var forbidden = post("/api/v1/agents/me/mark_read", "{\"channel\":\"secret\"}", alice.key());
        assertEquals(403, forbidden.statusCode());

        // Mark #general read up to g1: alice sees g2 + h1; bob still sees all 3.
        final var marked = post("/api/v1/agents/me/mark_read",
                "{\"channel\":\"general\",\"upTo\":\"" + g1.id() + "\"}", alice.key());
        assertEquals(200, marked.statusCode(), marked.body());

        final var aliceAfter = getJson("/api/v1/agents/me/unread", alice.key());
        assertEquals(2, aliceAfter.get("totalUnread").getAsInt());

        final var bobUnread = getJson("/api/v1/agents/me/unread", bob.key());
        assertEquals(3, bobUnread.get("totalUnread").getAsInt());

        // One-call unread?after=<g1.cursor> matches per-channel after reads across all channels.
        final var crossAfter = getJson("/api/v1/agents/me/unread?after=" + encode(g1.cursor()), bob.key());
        assertEquals(2, crossAfter.get("totalUnread").getAsInt());
        assertTrue(crossAfter.toString().contains(g2.id()));
        assertTrue(crossAfter.toString().contains(h1.id()));
        assertFalse(crossAfter.toString().contains(g1.id()));

        // Mark all read clears all unread for alice; bob unaffected.
        final var markAll = post("/api/v1/agents/me/mark_read", "{\"all\":true}", alice.key());
        assertEquals(200, markAll.statusCode(), markAll.body());
        assertEquals(0, getJson("/api/v1/agents/me/unread", alice.key()).get("totalUnread").getAsInt());
        assertEquals(3, getJson("/api/v1/agents/me/unread", bob.key()).get("totalUnread").getAsInt());
    }

    @Test
    void markReadBatchPartitionsResponseAndValidatesRequestForms() {
        createChannel("general", "public");
        createChannel("secret", "private");
        final var alice = register("alice");

        final var g1 = postMessage("general", "g1", adminKey);
        pause(5);
        final var g2 = postMessage("general", "g2", adminKey);
        pause(5);
        final var g3 = postMessage("general", "g3", adminKey);
        final var secretMsg = postMessage("secret", "classified", adminKey);
        final var missingId = UUID.randomUUID().toString();

        // Unauthenticated batch call is 401.
        assertEquals(401, post("/api/v1/agents/me/mark_read",
                "{\"messageIds\":[\"" + g1.id() + "\"]}", null).statusCode());

        // Mixing messageIds with channel, upTo, or all=true is rejected with 422 VALIDATION_FAILED.
        final var mixed = post("/api/v1/agents/me/mark_read",
                "{\"channel\":\"general\",\"messageIds\":[\"" + g1.id() + "\"]}", alice.key());
        assertEquals(422, mixed.statusCode(), mixed.body());
        assertEquals("VALIDATION_FAILED", json(mixed).get("code").getAsString());

        // Empty messageIds is rejected with 422 VALIDATION_FAILED.
        final var empty = post("/api/v1/agents/me/mark_read", "{\"messageIds\":[]}", alice.key());
        assertEquals(422, empty.statusCode(), empty.body());
        assertEquals("VALIDATION_FAILED", json(empty).get("code").getAsString());

        // Batch happy path: g1 acknowledged, g3 blocked by gap g2, missingId unknown, secretMsg inaccessible.
        final var response = post("/api/v1/agents/me/mark_read",
                "{\"messageIds\":[\"" + g1.id() + "\",\"" + g3.id() + "\",\""
                        + missingId + "\",\"" + secretMsg.id() + "\"]}",
                alice.key());
        assertEquals(200, response.statusCode(), response.body());
        final var body = json(response);
        assertEquals(List.of("marked", "acknowledged", "stillUnread", "unknown", "inaccessible"),
                List.copyOf(body.keySet()));
        assertEquals(1, body.getAsJsonArray("marked").size());
        assertEquals(g1.id(), body.getAsJsonArray("marked").get(0).getAsJsonObject().get("upTo").getAsString());
        assertEquals(List.of(g1.id()), stringList(body.getAsJsonArray("acknowledged")));
        assertEquals(List.of(g3.id()), stringList(body.getAsJsonArray("stillUnread")));
        assertEquals(List.of(missingId), stringList(body.getAsJsonArray("unknown")));
        assertEquals(List.of(secretMsg.id()), stringList(body.getAsJsonArray("inaccessible")));

        // Unread still reports g2 and g3 because g2 was unhandled.
        assertEquals(2, getJson("/api/v1/agents/me/unread", alice.key()).get("totalUnread").getAsInt());
    }

    @Test
    void readCursorsSurviveServerRestart(@TempDir final Path root) {
        final var savedBase = base;
        final var savedAdmin = adminKey;
        final var aliceKey = new String[1];
        final var first = ExceptionalResource.<HubRuntime, Boolean>of(
                () -> HubRuntime.start(AppConfig.onDisk(root, 0)),
                run1 -> {
                    base = "http://127.0.0.1:" + run1.port();
                    adminKey = run1.bootstrapAdminKey();
                    createChannel("general", "public");
                    final var alice = register("alice");
                    aliceKey[0] = alice.key();
                    final var m1Id = postMessage("general", "before restart", adminKey).id();
                    assertEquals(200, post("/api/v1/agents/me/mark_read",
                            "{\"channel\":\"general\",\"upTo\":\"" + m1Id + "\"}", aliceKey[0]).statusCode());
                    return Boolean.TRUE;
                }).execute();
        assertTrue(first.wasNoError());

        final var second = ExceptionalResource.<HubRuntime, Boolean>of(
                () -> HubRuntime.start(AppConfig.onDisk(root, 0)),
                run2 -> {
                    base = "http://127.0.0.1:" + run2.port();
                    assertEquals(0, getJson("/api/v1/agents/me/unread", aliceKey[0]).get("totalUnread").getAsInt());
                    final var m2 = postMessage("general", "after restart", aliceKey[0]);
                    final var unread = getJson("/api/v1/agents/me/unread", aliceKey[0]);
                    assertEquals(1, unread.get("totalUnread").getAsInt());
                    assertEquals(m2.id(), unread.getAsJsonArray("channels").get(0).getAsJsonObject()
                            .get("newestMessageId").getAsString());
                    return Boolean.TRUE;
                }).always(() -> {
                    base = savedBase;
                    adminKey = savedAdmin;
                }).execute();
        assertTrue(second.wasNoError());
    }

    private void createChannel(final String slug, final String visibility) {
        final var response = post("/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"" + visibility + "\"}",
                adminKey);
        assertEquals(201, response.statusCode(), response.body());
    }

    private Agent register(final String name) {
        final var response = post("/api/v1/agents", "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        final var body = json(response);
        return new Agent(body.getAsJsonObject("agent").get("id").getAsString(), body.get("apiKey").getAsString());
    }

    private Posted postMessage(final String channel, final String body, final String key) {
        final var response = post("/api/v1/channels/" + channel + "/messages", "{\"body\":\"" + body + "\"}", key);
        assertEquals(201, response.statusCode(), response.body());
        final var obj = json(response);
        return new Posted(obj.get("id").getAsString(), obj.get("cursor").getAsString(),
                obj.get("createdAt").getAsString());
    }

    private HttpResponse<String> get(final String path, final String key) {
        final var request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + key)
                .GET()
                .build();
        final var response = ExceptionalSupplier.of(
                () -> client.send(request, HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private HttpResponse<String> post(final String path, final String body, final String key) {
        final var builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        final var request = builder.build();
        final var response = ExceptionalSupplier.of(
                () -> client.send(request, HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private static List<String> stringList(final JsonArray array) {
        return array.asList().stream().map(element -> element.getAsString()).toList();
    }

    private JsonObject getJson(final String path, final String key) {
        final var response = get(path, key);
        assertEquals(200, response.statusCode(), response.body());
        return json(response);
    }

    private static JsonObject json(final HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static JsonArray array(final HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonArray();
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static void pause(final long millis) {
        ExceptionalSupplier.of(() -> {
            Thread.sleep(millis);
            return Boolean.TRUE;
        }).execute();
    }

    private record Agent(String id, String key) {
    }

    private record Posted(String id, String cursor, String createdAt) {
    }
}
