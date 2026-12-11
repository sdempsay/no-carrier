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
import java.util.ArrayList;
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

    /** Serialized-size cap small enough to force a trim, large enough for one short message. */
    private static final int SMALL_UNREAD_CAP = 1500;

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

    @Test
    void unreadResponsePagesPerChannelWithCountCapAndExactRemaining() {
        createChannel("general", "public");
        final var alice = register("alice");

        final var m1 = postMessage("general", "m1", adminKey);
        final var m2 = postMessage("general", "m2", adminKey);
        final var m3 = postMessage("general", "m3", adminKey);
        final var m4 = postMessage("general", "m4", adminKey);
        final var m5 = postMessage("general", "m5", adminKey);

        // Count cap: page 1 is the oldest two unread, newest-first, with exact remaining work.
        final var page1 = getJson("/api/v1/agents/me/unread?limit=2", alice.key());
        assertFalse(page1.get("truncated").getAsBoolean());
        assertEquals(2, page1.get("totalUnread").getAsInt());
        assertEquals(0, page1.getAsJsonArray("omittedChannels").size());
        final var first = page1.getAsJsonArray("channels").get(0).getAsJsonObject();
        assertEquals(2, first.getAsJsonArray("messages").size());
        assertEquals(m2.id(), first.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals(m1.id(), first.getAsJsonArray("messages").get(1).getAsJsonObject().get("id").getAsString());
        assertTrue(first.get("hasMore").getAsBoolean());
        assertEquals(3, first.get("remaining").getAsInt());
        assertTrue(first.get("remainingExact").getAsBoolean());
        assertNotNull(first.get("nextCursor"));
        assertEquals(first.get("cursor").getAsString(), first.get("nextCursor").getAsString());

        // The opaque nextCursor continues the channel: exactly the next two, one still owed.
        final var page2 = getJson("/api/v1/agents/me/unread?limit=2&after="
                + encode(first.get("nextCursor").getAsString()), alice.key());
        final var second = page2.getAsJsonArray("channels").get(0).getAsJsonObject();
        assertEquals(2, second.getAsJsonArray("messages").size());
        assertEquals(m4.id(), second.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals(m3.id(), second.getAsJsonArray("messages").get(1).getAsJsonObject().get("id").getAsString());
        assertTrue(second.get("hasMore").getAsBoolean());
        assertEquals(1, second.get("remaining").getAsInt());
        assertTrue(second.get("remainingExact").getAsBoolean());

        // Exhaustion: one message left, no continuation cursor in the JSON at all.
        final var page3 = getJson("/api/v1/agents/me/unread?limit=2&after="
                + encode(second.get("nextCursor").getAsString()), alice.key());
        final var third = page3.getAsJsonArray("channels").get(0).getAsJsonObject();
        assertEquals(1, third.getAsJsonArray("messages").size());
        assertEquals(m5.id(), third.getAsJsonArray("messages").get(0).getAsJsonObject().get("id").getAsString());
        assertFalse(third.get("hasMore").getAsBoolean());
        assertEquals(0, third.get("remaining").getAsInt());
        assertFalse(third.has("nextCursor"));
    }

    @Test
    void unreadSizeCapTrimsToTheOldestMessagesThatFitAndResumesExactly() {
        final var cappedRuntime = startSizeCapped();
        final var savedBase = base;
        final var savedAdmin = adminKey;
        try {
            base = "http://127.0.0.1:" + cappedRuntime.port();
            adminKey = cappedRuntime.bootstrapAdminKey();
            createChannel("general", "public");
            final var alice = register("alice");

            final var ids = new ArrayList<String>();
            for (int i = 1; i <= 8; i++) {
                ids.add(postMessage("general", "m" + i, adminKey).id());
            }

            final var unread = getJson("/api/v1/agents/me/unread", alice.key());
            assertTrue(unread.get("truncated").getAsBoolean());
            assertEquals(0, unread.getAsJsonArray("omittedChannels").size());
            assertEquals(1, unread.getAsJsonArray("channels").size());
            final var channel = unread.getAsJsonArray("channels").get(0).getAsJsonObject();
            final var messages = channel.getAsJsonArray("messages");
            assertTrue(messages.size() < 8, "size cap must trim below the full page");
            assertEquals(messages.size(), unread.get("totalUnread").getAsInt());
            assertTrue(channel.get("hasMore").getAsBoolean());
            assertEquals(8 - messages.size(), channel.get("remaining").getAsInt());
            assertTrue(channel.get("remainingExact").getAsBoolean());
            assertNotNull(channel.get("nextCursor"));

            // Trimming keeps the oldest messages: the kept ids are exactly the first k posted,
            // still in newest-first wire order.
            final var kept = new ArrayList<String>();
            for (final var element : messages) {
                kept.add(element.getAsJsonObject().get("id").getAsString());
            }
            assertEquals(ids.subList(0, kept.size()).reversed(), kept);

            // The continuation resumes exactly where the trim ended: the oldest message of the
            // next page is the first dropped one, so nothing is skipped or duplicated.
            final var next = getJson("/api/v1/agents/me/unread?after="
                    + encode(channel.get("nextCursor").getAsString()), alice.key());
            final var nextChannel = next.getAsJsonArray("channels").get(0).getAsJsonObject();
            final var nextMessages = nextChannel.getAsJsonArray("messages");
            assertEquals(ids.get(kept.size()),
                    nextMessages.get(nextMessages.size() - 1).getAsJsonObject().get("id").getAsString());
        } finally {
            base = savedBase;
            adminKey = savedAdmin;
            cappedRuntime.close();
        }
    }

    @Test
    void unreadSizeCapOmitsChannelsThatCannotFitAndReportsThemExplicitly() {
        final var cappedRuntime = startSizeCapped();
        final var savedBase = base;
        final var savedAdmin = adminKey;
        try {
            base = "http://127.0.0.1:" + cappedRuntime.port();
            adminKey = cappedRuntime.bootstrapAdminKey();
            createChannel("big", "public");
            createChannel("small", "public");
            final var alice = register("alice");

            postMessage("big", "x".repeat(4000), adminKey);
            postMessage("small", "tiny", adminKey);

            final var unread = getJson("/api/v1/agents/me/unread", alice.key());
            assertTrue(unread.get("truncated").getAsBoolean());

            // The channel that fits is served whole; the one that cannot fit is reported,
            // never silently dropped.
            final var channels = unread.getAsJsonArray("channels");
            assertEquals(1, channels.size());
            final var small = channels.get(0).getAsJsonObject();
            assertEquals("small", small.get("slug").getAsString());
            assertFalse(small.get("hasMore").getAsBoolean());
            assertEquals(0, small.get("remaining").getAsInt());

            final var omitted = unread.getAsJsonArray("omittedChannels");
            assertEquals(1, omitted.size());
            assertEquals("big", omitted.get(0).getAsJsonObject().get("slug").getAsString());
            assertEquals(1, omitted.get(0).getAsJsonObject().get("remaining").getAsInt());
            assertTrue(omitted.get(0).getAsJsonObject().get("remainingExact").getAsBoolean());
        } finally {
            base = savedBase;
            adminKey = savedAdmin;
            cappedRuntime.close();
        }
    }

    private HubRuntime startSizeCapped() {
        final var started = ExceptionalSupplier.of(
                () -> HubRuntime.start(AppConfig.inMemoryForTests(0).withMaxUnreadBytes(SMALL_UNREAD_CAP)))
                .execute();
        assertTrue(started.wasNoError());
        return started.response();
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
