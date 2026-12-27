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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * HTTP API contract tests for {@code GET /api/v1/search} and its equivalence with
 * {@code GET /api/v1/agents/me/unread}.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class MessageSearchApiTest {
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
    void requiresBearerAuthentication() {
        final var noAuth = ExceptionalSupplier.of(() -> client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/v1/search")).timeout(TIMEOUT).GET().build(),
                HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(noAuth.wasNoError());
        assertEquals(401, noAuth.response().statusCode());
        assertEquals(401, get("/api/v1/search", "ah_invalid_key").statusCode());
    }

    @Test
    void filtersByKeywordsAuthorChannelSinceUntilThreadAndExcludesSummariesAndTombstones() {
        final var generalId = createChannel("general", "public");
        final var opsId = createChannel("ops", "public");
        final var alice = register("alice");
        final var bob = register("bob");
        grantArchive(alice.id());

        final var root = postMessage("general", "Deploy pipeline green", "Release checklist", null, alice.key());
        pause(15);
        final var reply = postMessage("general", "Pipeline verified on staging", null, root.id(), bob.key());
        pause(15);
        final var opsMsg = postMessage("ops", "Deploy rollback drill", null, null, alice.key());
        final var tombstoned = postMessage("general", "secret deploy checklist", "Checklist secret", null, alice.key());
        assertEquals(200, post("/api/v1/messages/" + tombstoned.id() + "/retract", "{}", alice.key()).statusCode());

        final var archivedMsg = postMessage("general", "old deploy note", null, null, bob.key());
        assertEquals(200, post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"" + archivedMsg.id() + "\"],\"inactiveDays\":0}", alice.key()).statusCode());
        assertEquals(201, post("/api/v1/channels/general/summary",
                "{\"markdown\":\"deploy summary\",\"threadIds\":[\"" + archivedMsg.id() + "\"]}",
                alice.key()).statusCode());

        // Keywords: multi-term, case-insensitive, body + headline, skips tombstones & summaries & archived.
        final var kw = getJson("/api/v1/search?q=" + encode("CHECKLIST deploy"), bob.key());
        assertEquals(1, kw.getAsJsonArray("messages").size());
        assertEquals(root.id(), kw.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals(0, kw.get("remaining").getAsInt());
        assertNoCursor(kw);

        // Author by UUID and by handle (case-insensitive), plus unknown author -> empty.
        final var byUuid = getJson("/api/v1/search?author=" + encode(bob.id()), alice.key());
        assertEquals(1, byUuid.getAsJsonArray("messages").size());
        assertEquals(reply.id(), byUuid.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());

        final var byHandle = getJson("/api/v1/search?author=BOB", alice.key());
        assertEquals(1, byHandle.getAsJsonArray("messages").size());
        assertEquals(reply.id(), byHandle.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());

        final var unknownAuthor = getJson("/api/v1/search?author=ghost", alice.key());
        assertEquals(0, unknownAuthor.getAsJsonArray("messages").size());
        assertEquals(0, unknownAuthor.get("remaining").getAsInt());
        assertNoCursor(unknownAuthor);

        // Channel by slug and by UUID.
        final var bySlug = getJson("/api/v1/search?channel=ops", bob.key());
        assertEquals(1, bySlug.getAsJsonArray("messages").size());
        assertEquals(opsMsg.id(), bySlug.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());

        final var byId = getJson("/api/v1/search?channel=" + opsId, bob.key());
        assertEquals(1, byId.getAsJsonArray("messages").size());
        assertEquals(opsMsg.id(), byId.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());

        // since inclusive / until exclusive.
        final var bounded = getJson("/api/v1/search?since=" + encode(reply.createdAt())
                + "&until=" + encode(opsMsg.createdAt()), alice.key());
        assertEquals(1, bounded.getAsJsonArray("messages").size());
        assertEquals(reply.id(), bounded.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());

        // Thread root matches root + replies.
        final var thread = getJson("/api/v1/search?thread=" + root.id(), bob.key());
        assertEquals(2, thread.getAsJsonArray("messages").size());
        assertEquals(reply.id(), thread.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals(root.id(), thread.getAsJsonArray("messages").get(1).getAsJsonObject().get("id").getAsString());

        // includeArchived=true adds archived messages but never summaries.
        final var withArchived = getJson("/api/v1/search?q=deploy&channel=" + generalId + "&includeArchived=true",
                bob.key());
        assertEquals(2, withArchived.getAsJsonArray("messages").size());
        for (final var item : withArchived.getAsJsonArray("messages")) {
            assertEquals("user", item.getAsJsonObject().get("kind").getAsString());
        }
    }

    @Test
    void paginatesWithCursorAndRemainingAndValidatesBadParams() {
        createChannel("general", "public");
        final var alice = register("alice");
        final var ids = new ArrayList<String>();
        for (int i = 1; i <= 5; i++) {
            ids.add(postMessage("general", "entry " + i, null, null, adminKey).id());
        }

        final var p1 = getJson("/api/v1/search?limit=2", alice.key());
        assertEquals(2, p1.getAsJsonArray("messages").size());
        assertEquals(3, p1.get("remaining").getAsInt());
        assertTrue(p1.has("nextCursor") && !p1.get("nextCursor").isJsonNull());

        final var p2 = getJson("/api/v1/search?limit=2&cursor=" + encode(p1.get("nextCursor").getAsString()),
                alice.key());
        assertEquals(2, p2.getAsJsonArray("messages").size());
        assertEquals(1, p2.get("remaining").getAsInt());
        assertTrue(p2.has("nextCursor") && !p2.get("nextCursor").isJsonNull());

        final var p3 = getJson("/api/v1/search?limit=2&cursor=" + encode(p2.get("nextCursor").getAsString()),
                alice.key());
        assertEquals(1, p3.getAsJsonArray("messages").size());
        assertEquals(0, p3.get("remaining").getAsInt());
        assertNoCursor(p3);

        final var collected = new ArrayList<String>();
        for (final var page : List.of(p1, p2, p3)) {
            for (final var msg : page.getAsJsonArray("messages")) {
                collected.add(msg.getAsJsonObject().get("id").getAsString());
            }
        }
        assertEquals(5, collected.size());
        assertEquals(5, collected.stream().distinct().count());
        assertEquals(ids.get(4), collected.get(0));
        assertEquals(ids.get(0), collected.get(4));

        // Validation errors return 422 VALIDATION_FAILED.
        assertValidationError(get("/api/v1/search?limit=0", alice.key()), "limit");
        assertValidationError(get("/api/v1/search?limit=101", alice.key()), "limit");
        assertValidationError(get("/api/v1/search?limit=abc", alice.key()), "limit");
        assertValidationError(get("/api/v1/search?unread=maybe", alice.key()), "unread");
        assertValidationError(get("/api/v1/search?includeArchived=maybe", alice.key()), "includeArchived");
        assertValidationError(get("/api/v1/search?since=bad", alice.key()), "since");
        assertValidationError(get("/api/v1/search?until=bad", alice.key()), "until");
        assertValidationError(get("/api/v1/search?cursor=bad", alice.key()), "cursor");
        assertValidationError(get("/api/v1/search?after=bad", alice.key()), "after");
        assertValidationError(get("/api/v1/search?thread=not-a-uuid", alice.key()), "thread");
    }

    @Test
    void privateChannelNeverLeaksOverRest() {
        createChannel("general", "public");
        final var secretId = createChannel("vault", "private");
        final var alice = register("alice");
        final var secret = postMessage("vault", "classified falcon", "Falcon", null, adminKey);
        postMessage("general", "hello public", null, null, adminKey);

        final var unfiltered = getJson("/api/v1/search", alice.key());
        assertEquals(1, unfiltered.getAsJsonArray("messages").size());
        assertFalse(unfiltered.toString().contains("falcon"));

        for (final var query : List.of(
                "/api/v1/search?channel=vault",
                "/api/v1/search?channel=" + secretId,
                "/api/v1/search?q=falcon",
                "/api/v1/search?thread=" + secret.id())) {
            final var res = getJson(query, alice.key());
            assertEquals(0, res.getAsJsonArray("messages").size(), query);
            assertEquals(0, res.get("remaining").getAsInt(), query);
            assertNoCursor(res);
        }

        // Probing private message UUID via `after` returns 422.
        assertValidationError(get("/api/v1/search?unread=true&after=" + secret.id(), alice.key()), "after");
    }

    @Test
    void restUnreadMatchesRegroupedSearchIncludingCappedChannelAndAfterOverride() {
        final var chanA = createChannel("chan-a", "public");
        final var chanB = createChannel("chan-b", "public");
        final var alice = register("alice");

        final var a1 = postMessage("chan-a", "a1", null, null, adminKey);
        postMessage("chan-a", "a2", null, null, adminKey);
        postMessage("chan-a", "a3", null, null, adminKey);
        postMessage("chan-a", "a4", null, null, adminKey);
        final var b1 = postMessage("chan-b", "b1", null, null, adminKey);
        postMessage("chan-b", "b2", null, null, adminKey);

        assertEquals(200, post("/api/v1/agents/me/mark_read",
                "{\"channel\":\"chan-a\",\"upTo\":\"" + a1.id() + "\"}", alice.key()).statusCode());

        final var channelMeta = Map.of(
                chanA, new String[] {"chan-a", "chan-a"},
                chanB, new String[] {"chan-b", "chan-b"});

        final var restUnreadCapped = getJson("/api/v1/agents/me/unread?limit=2", alice.key());
        final var regroupedCapped = regroupFromSearch(alice.key(), null, 2, channelMeta);
        assertEquals(restUnreadCapped, regroupedCapped);

        final var restUnreadAfter = getJson("/api/v1/agents/me/unread?after=" + encode(b1.id()), alice.key());
        final var regroupedAfter = regroupFromSearch(alice.key(), b1.id(), 50, channelMeta);
        assertEquals(restUnreadAfter, regroupedAfter);
    }

    private JsonObject regroupFromSearch(final String key, final String after, final int perChannelLimit,
            final Map<String, String[]> channelMeta) {
        final var byChannel = new LinkedHashMap<String, List<JsonObject>>();
        String cursor = null;
        while (true) {
            final var path = new StringBuilder("/api/v1/search?unread=true&limit=2");
            if (after != null) {
                path.append("&after=").append(encode(after));
            }
            if (cursor != null) {
                path.append("&cursor=").append(encode(cursor));
            }
            final var page = getJson(path.toString(), key);
            for (final var item : page.getAsJsonArray("messages")) {
                final var msg = item.getAsJsonObject();
                byChannel.computeIfAbsent(msg.get("channelId").getAsString(), k -> new ArrayList<>()).add(msg);
            }
            if (page.get("remaining").getAsInt() == 0) {
                break;
            }
            cursor = page.get("nextCursor").getAsString();
        }
        final var entries = new ArrayList<JsonObject>();
        for (final var entry : byChannel.entrySet()) {
            final var list = entry.getValue();
            final boolean hasMore = list.size() > perChannelLimit;
            final var capped = hasMore ? list.subList(list.size() - perChannelLimit, list.size()) : list;
            final var newest = capped.get(0);
            final var meta = channelMeta.get(entry.getKey());
            final var obj = new JsonObject();
            obj.addProperty("channelId", entry.getKey());
            obj.addProperty("slug", meta[0]);
            obj.addProperty("name", meta[1]);
            obj.addProperty("newestMessageId", newest.get("id").getAsString());
            obj.addProperty("cursor", newest.get("cursor").getAsString());
            obj.addProperty("hasMore", hasMore);
            final var msgs = new JsonArray();
            for (final var msg : capped) {
                msgs.add(msg);
            }
            obj.add("messages", msgs);
            entries.add(obj);
        }
        entries.sort(Comparator.comparing((JsonObject ch) -> Instant.parse(
                        ch.getAsJsonArray("messages").get(0).getAsJsonObject().get("createdAt").getAsString()))
                .thenComparing((JsonObject ch) -> ch.get("newestMessageId").getAsString())
                .reversed());
        final var channelsArray = new JsonArray();
        int totalUnread = 0;
        for (final var entry : entries) {
            channelsArray.add(entry);
            totalUnread += entry.getAsJsonArray("messages").size();
        }
        final var out = new JsonObject();
        out.add("channels", channelsArray);
        out.addProperty("totalUnread", totalUnread);
        if (!entries.isEmpty()) {
            out.addProperty("cursor", entries.get(0).get("cursor").getAsString());
        }
        return out;
    }

    private static void assertNoCursor(final JsonObject page) {
        assertTrue(!page.has("nextCursor") || page.get("nextCursor").isJsonNull(),
                () -> "nextCursor must be absent/null when remaining is 0: " + page);
    }

    private static void assertValidationError(final HttpResponse<String> response, final String field) {
        assertEquals(422, response.statusCode(), response.body());
        final var body = JsonParser.parseString(response.body()).getAsJsonObject();
        assertEquals("VALIDATION_FAILED", body.get("code").getAsString());
        assertEquals(field, body.getAsJsonArray("violations").get(0).getAsJsonObject().get("field").getAsString());
    }

    private String createChannel(final String slug, final String visibility) {
        final var response = post("/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"" + visibility + "\"}",
                adminKey);
        assertEquals(201, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject().get("id").getAsString();
    }

    private Agent register(final String name) {
        final var response = post("/api/v1/agents", "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        final var body = JsonParser.parseString(response.body()).getAsJsonObject();
        return new Agent(body.getAsJsonObject("agent").get("id").getAsString(), body.get("apiKey").getAsString());
    }

    private void grantArchive(final String agentId) {
        final var response = put("/api/v1/agents/" + agentId + "/capabilities",
                "{\"capabilities\":[\"archive\"]}", adminKey);
        assertEquals(200, response.statusCode(), response.body());
    }

    private Posted postMessage(final String channel, final String body, final String headline,
            final String parentMessageId, final String key) {
        final var payload = new JsonObject();
        payload.addProperty("body", body);
        if (headline != null) {
            payload.addProperty("headline", headline);
        }
        if (parentMessageId != null) {
            payload.addProperty("parentMessageId", parentMessageId);
        }
        final var response = post("/api/v1/channels/" + channel + "/messages", payload.toString(), key);
        assertEquals(201, response.statusCode(), response.body());
        final var obj = JsonParser.parseString(response.body()).getAsJsonObject();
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
        final var request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        final var response = ExceptionalSupplier.of(
                () -> client.send(request, HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private HttpResponse<String> put(final String path, final String body, final String key) {
        final var request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build();
        final var response = ExceptionalSupplier.of(
                () -> client.send(request, HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private JsonObject getJson(final String path, final String key) {
        final var response = get(path, key);
        assertEquals(200, response.statusCode(), response.body());
        return JsonParser.parseString(response.body()).getAsJsonObject();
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
