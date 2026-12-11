package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.CountDownLatch;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * HTTP contract tests against a real server on an ephemeral port.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
class HttpApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;

    @BeforeEach
    void setUp() throws IOException {
        runtime = HubRuntime.start(AppConfig.inMemoryForTests(0));
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        base = "http://127.0.0.1:" + runtime.port();
        adminKey = runtime.bootstrapAdminKey();
        assertNotNull(adminKey, "first start must bootstrap an administrator");
    }

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void healthIsOpenAndReady() throws Exception {
        final var response = get("/health", null, null);

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        final var body = json(response);
        assertEquals("UP", body.get("status").getAsString());
        assertTrue(body.get("ready").getAsBoolean());
        assertNotNull(response.headers().firstValue("X-Request-Id").orElse(null));
    }

    @Test
    void requestIdIsEchoedWhenValidAndMintedOtherwise() throws Exception {
        final var supplied = UUID.randomUUID().toString();
        final var echoed = get("/health", null, supplied);
        assertEquals(supplied, echoed.headers().firstValue("X-Request-Id").orElse(null));

        final var minted = get("/health", null, "not-a-uuid");
        final var value = minted.headers().firstValue("X-Request-Id").orElse(null);
        assertNotNull(value);
        assertFalse(supplied.equals(value));
        assertEquals(36, value.length());
    }

    @Test
    void missingCredentialsAreRejected() throws Exception {
        for (final var path : new String[] {"/api/v1/agents", "/api/v1/channels", "/api/v1/channels/general"}) {
            final var response = get(path, null, null);
            assertEquals(401, response.statusCode(), path);
            assertEquals("UNAUTHORIZED", json(response).get("code").getAsString());
        }
    }

    @Test
    void wrongKeyIsRejected() throws Exception {
        final var response = get("/api/v1/channels", "not-the-key", null);
        assertEquals(401, response.statusCode());
        assertEquals("UNAUTHORIZED", json(response).get("code").getAsString());
    }

    @Test
    void nonAdminCannotManageChannelsOrCreateAgents() throws Exception {
        final var agentKey = registerAgent("helper");

        final var channels = post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}", agentKey);
        assertEquals(403, channels.statusCode());
        assertEquals("FORBIDDEN", json(channels).get("code").getAsString());

        final var created = post("/api/v1/agents", "{\"name\":\"sidekick\",\"kind\":\"automated\"}", agentKey);
        assertEquals(403, created.statusCode());
        assertEquals("FORBIDDEN", json(created).get("code").getAsString());
    }

    @Test
    void adminRegistersAgentAndAgentAuthenticates() throws Exception {
        final var agentKey = registerAgent("scout");

        final var channels = get("/api/v1/channels", agentKey, null);
        assertEquals(200, channels.statusCode());
    }

    @Test
    void adminSeesAgents() throws Exception {
        registerAgent("scout");

        final var response = get("/api/v1/agents", adminKey, null);
        assertEquals(200, response.statusCode());
        assertEquals(2, array(response).size());
    }

    @Test
    void channelIsResolvableBySlugAndById() throws Exception {
        final var created = post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}", adminKey);
        assertEquals(201, created.statusCode());

        final var body = json(created);
        final var id = body.get("id").getAsString();
        assertEquals("general", body.get("slug").getAsString());
        assertEquals("/api/v1/channels/" + id, created.headers().firstValue("Location").orElse(null));

        final var bySlug = get("/api/v1/channels/general", adminKey, null);
        assertEquals(200, bySlug.statusCode());
        assertEquals(id, json(bySlug).get("id").getAsString());

        final var byId = get("/api/v1/channels/" + id, adminKey, null);
        assertEquals(200, byId.statusCode());
        assertEquals("general", json(byId).get("slug").getAsString());
    }

    @Test
    void duplicateChannelSlugConflicts() throws Exception {
        assertEquals(201, post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}", adminKey)
                .statusCode());

        final var duplicate = post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"Other\"}", adminKey);
        assertEquals(409, duplicate.statusCode());
        assertEquals("CONFLICT", json(duplicate).get("code").getAsString());
    }

    @Test
    void unknownChannelIsNotFound() throws Exception {
        final var response = get("/api/v1/channels/nope", adminKey, null);
        assertEquals(404, response.statusCode());
        assertEquals("NOT_FOUND", json(response).get("code").getAsString());
        assertNotNull(json(response).get("requestId").getAsString());
    }

    @Test
    void unknownRouteIsNotFound() throws Exception {
        final var response = get("/api/v1/nope", adminKey, null);
        assertEquals(404, response.statusCode());
        assertEquals("NOT_FOUND", json(response).get("code").getAsString());
    }

    @Test
    void messagePostAndRetrieveRoundTrip() throws Exception {
        final var channel = createChannel("general");

        final var posted = post("/api/v1/channels/general/messages",
                "{\"body\":\"hello from no-carrier\",\"format\":\"plain\"}", adminKey);
        assertEquals(201, posted.statusCode());

        final var created = json(posted);
        final var messageId = created.get("id").getAsString();
        assertEquals("/api/v1/messages/" + messageId, posted.headers().firstValue("Location").orElse(null));
        assertEquals("hello from no-carrier", created.get("body").getAsString());
        assertEquals(channel, created.get("channelId").getAsString());
        assertFalse(created.get("deleted").getAsBoolean());

        final var listed = get("/api/v1/channels/general/messages", adminKey, null);
        assertEquals(200, listed.statusCode());
        final var messages = array(listed);
        assertEquals(1, messages.size());
        assertEquals(messageId, messages.get(0).getAsJsonObject().get("id").getAsString());
    }

    @Test
    void replyKeepsThreadRoot() throws Exception {
        createChannel("general");

        final var root = json(post("/api/v1/channels/general/messages", "{\"body\":\"root\"}", adminKey));
        final var rootId = root.get("id").getAsString();

        final var reply = post("/api/v1/channels/general/messages",
                "{\"body\":\"reply\",\"parentMessageId\":\"" + rootId + "\"}", adminKey);
        assertEquals(201, reply.statusCode());

        final var body = json(reply);
        assertEquals(rootId, body.get("threadId").getAsString());
        assertEquals(rootId, body.get("parentMessageId").getAsString());
    }

    @Test
    void messagesPaginateWithLimit() throws Exception {
        createChannel("general");
        for (int i = 0; i < 4; i++) {
            assertEquals(201, post("/api/v1/channels/general/messages", "{\"body\":\"m" + i + "\"}", adminKey)
                    .statusCode());
        }

        final var page = get("/api/v1/channels/general/messages?limit=2", adminKey, null);
        assertEquals(200, page.statusCode());
        assertEquals(2, array(page).size());

        final var invalid = get("/api/v1/channels/general/messages?limit=500", adminKey, null);
        assertEquals(422, invalid.statusCode());
        assertFalse(json(invalid).getAsJsonArray("violations").isEmpty());
    }

    @Test
    void oversizedMessageIsRejectedBeforePersistence() throws Exception {
        createChannel("general");

        final var big = "x".repeat(runtime.config().maxMessageSize() + 1);
        final var response = post("/api/v1/channels/general/messages",
                "{\"body\":\"" + big + "\"}", adminKey);
        assertEquals(413, response.statusCode());
        assertEquals("PAYLOAD_TOO_LARGE", json(response).get("code").getAsString());

        final var listed = get("/api/v1/channels/general/messages", adminKey, null);
        assertEquals(0, array(listed).size());
    }

    @Test
    void emptyMessageIsRejectedWithViolations() throws Exception {
        createChannel("general");

        final var response = post("/api/v1/channels/general/messages", "{\"body\":\"  \"}", adminKey);
        assertEquals(422, response.statusCode());

        final var error = json(response);
        assertEquals("VALIDATION_FAILED", error.get("code").getAsString());
        assertEquals("body", error.getAsJsonArray("violations").get(0).getAsJsonObject().get("field").getAsString());
    }

    @Test
    void malformedJsonIsRejected() throws Exception {
        createChannel("general");

        final var response = post("/api/v1/channels/general/messages", "{not json", adminKey);
        assertEquals(422, response.statusCode());
    }

    @Test
    void heartbeatUpdatesLastSeenOnly() throws Exception {
        final var agent = json(post("/api/v1/agents", "{\"name\":\"pulse\",\"kind\":\"automated\"}", adminKey));
        final var agentId = agent.getAsJsonObject("agent").get("id").getAsString();
        final var before = agent.getAsJsonObject("agent");

        final var response = post("/api/v1/agents/" + agentId + "/heartbeat", null, adminKey);
        assertEquals(200, response.statusCode());

        final var after = json(response);
        assertNull(before.get("lastSeenAt"), "a new agent has never been seen");
        assertNotNull(after.get("lastSeenAt"), "heartbeat records lastSeenAt");
        assertEquals(before.get("declaredStatus").getAsString(), after.get("declaredStatus").getAsString());
        assertEquals(before.get("lifecycleState").getAsString(), after.get("lifecycleState").getAsString());
    }

    @Test
    void agentCannotHeartbeatForAnotherAgent() throws Exception {
        final var agentId = json(post("/api/v1/agents", "{\"name\":\"one\",\"kind\":\"automated\"}", adminKey))
                .getAsJsonObject("agent").get("id").getAsString();
        final var otherKey = registerAgent("two");

        final var response = post("/api/v1/agents/" + agentId + "/heartbeat", null, otherKey);
        assertEquals(403, response.statusCode());
    }

    @Test
    void privateChannelIsHiddenFromAgents() throws Exception {
        final var created = post("/api/v1/channels",
                "{\"slug\":\"backroom\",\"name\":\"Backroom\",\"visibility\":\"private\"}", adminKey);
        assertEquals(201, created.statusCode());
        final var id = json(created).get("id").getAsString();

        final var agentKey = registerAgent("nosy");
        assertEquals(403, get("/api/v1/channels/" + id, agentKey, null).statusCode());
        assertEquals(403, get("/api/v1/channels/backroom", agentKey, null).statusCode());

        final var listed = get("/api/v1/channels", agentKey, null);
        assertEquals(200, listed.statusCode());
        assertEquals(0, array(listed).size());
    }

    @Test
    void privateChannelRejectsBothReadsAndWritesFromAgents() throws Exception {
        final var created = post("/api/v1/channels",
                "{\"slug\":\"backroom\",\"name\":\"Backroom\",\"visibility\":\"private\"}", adminKey);
        assertEquals(201, created.statusCode());
        final var id = json(created).get("id").getAsString();
        final var agentKey = registerAgent("nosy");

        final var read = get("/api/v1/channels/" + id + "/messages", agentKey, null);
        assertEquals(403, read.statusCode(), "agents must not read private channel messages");
        assertEquals("FORBIDDEN", json(read).get("code").getAsString());

        final var write = post("/api/v1/channels/" + id + "/messages",
                "{\"body\":\"let me in\"}", agentKey);
        assertEquals(403, write.statusCode(), "agents must not post to private channels");
        assertEquals("FORBIDDEN", json(write).get("code").getAsString());

        final var adminWrite = post("/api/v1/channels/" + id + "/messages",
                "{\"body\":\"admins only\"}", adminKey);
        assertEquals(201, adminWrite.statusCode(), adminWrite.body());
    }

    @Test
    void privateChannelRejectsWritesEvenBySlug() throws Exception {
        assertEquals(201, post("/api/v1/channels",
                "{\"slug\":\"backroom\",\"name\":\"Backroom\",\"visibility\":\"private\"}", adminKey).statusCode());
        final var agentKey = registerAgent("slugger");

        assertEquals(403, get("/api/v1/channels/backroom/messages", agentKey, null).statusCode());
        assertEquals(403, post("/api/v1/channels/backroom/messages",
                "{\"body\":\"bypassing the id\"}", agentKey).statusCode());
    }

    @Test
    void publicChannelStillAcceptsAgentReadsAndWrites() throws Exception {
        createChannel("general");
        final var agentKey = registerAgent("talker");

        assertEquals(201, post("/api/v1/channels/general/messages",
                "{\"body\":\"hello room\"}", agentKey).statusCode());
        final var listed = get("/api/v1/channels/general/messages", agentKey, null);
        assertEquals(200, listed.statusCode());
        assertEquals(1, array(listed).size());
    }

    @Test
    void messagesExposeOpaqueCursorsThatRoundTrip() throws Exception {
        createChannel("general");
        for (int i = 1; i <= 3; i++) {
            assertEquals(201, post("/api/v1/channels/general/messages",
                    "{\"body\":\"line " + i + "\"}", adminKey).statusCode());
        }

        final var first = array(get("/api/v1/channels/general/messages?limit=2", adminKey, null));
        assertEquals(2, first.size());
        final var newestCursor = first.get(0).getAsJsonObject().get("cursor").getAsString();
        final var oldestCursor = first.get(1).getAsJsonObject().get("cursor").getAsString();
        assertNotEquals(newestCursor, oldestCursor);

        // Strictly older than the newest message: line 2 and line 1, newest first.
        final var older = array(get("/api/v1/channels/general/messages?before=" + urlEncode(newestCursor),
                adminKey, null));
        assertEquals(2, older.size());
        assertEquals("line 2", older.get(0).getAsJsonObject().get("body").getAsString());
        assertEquals("line 1", older.get(1).getAsJsonObject().get("body").getAsString());

        // Resuming from the oldest cursor of page one yields only what came after it.
        final var backToFirst = array(get(
                "/api/v1/channels/general/messages?after=" + urlEncode(older.get(older.size() - 1)
                        .getAsJsonObject().get("cursor").getAsString()),
                adminKey, null));
        assertEquals(2, backToFirst.size());

        final var newer = array(get("/api/v1/channels/general/messages?after=" + urlEncode(oldestCursor),
                adminKey, null));
        assertEquals(1, newer.size());
        assertEquals("line 3", newer.get(0).getAsJsonObject().get("body").getAsString());
    }

    @Test
    void malformedCursorIsRejectedAsAValidationError() throws Exception {
        createChannel("general");

        final var notBase64 = get("/api/v1/channels/general/messages?before=not-a-cursor", adminKey, null);
        assertEquals(422, notBase64.statusCode());
        assertEquals("VALIDATION_FAILED", json(notBase64).get("code").getAsString());

        // Decodes as base64 but is not a cursor.
        final var validBase64 = get("/api/v1/channels/general/messages?before=bm90LWEtY3Vyc29y",
                adminKey, null);
        assertEquals(422, validBase64.statusCode(), "a decodable but non-cursor token must still fail");

        // The old timestamp format must not be silently accepted.
        final var legacyIso = get("/api/v1/channels/general/messages?before=2026-01-01T00%3A00%3A00Z",
                adminKey, null);
        assertEquals(422, legacyIso.statusCode(), "raw timestamps are no longer accepted as cursors");
    }

    @Test
    void consoleIsServedWithoutAKey() throws Exception {
        final var root = get("/", null, null);
        assertEquals(200, root.statusCode());
        assertTrue(root.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(root.body().contains("no-carrier"), "console should render its own shell");
        assertTrue(root.body().contains("wait=25"), "console should use the long-poll endpoint");
        assertTrue(root.body().contains("/api/v1/agents/me"), "console should identify the pasted key");
        assertTrue(root.headers().firstValue("Cache-Control").orElse("").contains("no-store"));

        final var named = get("/index.html", null, null);
        assertEquals(200, named.statusCode());
    }

    @Test
    void consoleDoesNotBreakSubsequentRequests() throws Exception {
        assertEquals(200, get("/health", null, null).statusCode());
        assertEquals(200, get("/", null, null).statusCode());

        final var after = get("/health", null, null);
        assertEquals(200, after.statusCode(), "server must still answer after serving the console");
        assertEquals("UP", json(after).get("status").getAsString());

        assertEquals(200, get("/", null, null).statusCode());
        assertEquals(200, get("/health", null, null).statusCode());

        final var chans = get("/api/v1/channels", adminKey, null);
        assertEquals(200, chans.statusCode(), "authenticated routes must still work after the console");
    }

    @Test
    void consoleShellNeverContainsTheApiKey() throws Exception {
        final var shell = get("/", null, null).body();
        assertFalse(shell.contains(adminKey), "the console shell must not embed a credential");
        assertFalse(shell.contains("__AGENT_HUB_VERSION__"), "the POM version token must be substituted at serve time");
        assertTrue(shell.matches("(?s).*Settings</h3>\\s*<span[^>]*>[0-9]+\\.[0-9]+\\.[0-9]+[^<]*</span>.*"),
                "the console shell should show the POM version next to Settings");
        assertTrue(shell.contains("/api/v1/agents/me/credentials/rotate"),
                "the console shell should include the self-service credential rotation endpoint");
        assertTrue(shell.contains("/credentials/\" + cred.id + \"/rotate"),
                "the console shell should include the admin credential rotation endpoint");
        assertTrue(shell.contains("aria-label=\"Key rotated\""),
                "the console shell should include the rotated-key dialog");
        assertTrue(shell.contains("A credential rotation is already in progress."),
                "the console shell should warn when a rotation is already in flight");
        assertTrue(shell.contains("x-show=\"cred.state === 'revoked' && cred.current\" "
                        + "@click=\"askRestoreCredential(cred)\""),
                "the console should offer Restore only for the current revoked credential");
        assertTrue(shell.contains("setCredentialState(payload, \"active\")"),
                "the console restore confirmation should reactivate the credential");
        assertFalse(shell.contains("askRestoreCredential(cred)\" x-show=\"cred.state === 'revoked'\""),
                "a merely revoked (rotated-away) credential must not offer Restore");
        assertTrue(shell.matches("(?s).*cred\\.current\\s*\\?\\s*\"This key \\(\" \\+ cred\\.id\\.slice\\(0, 8\\) \\+ \".*?"
                        + "current key, so it can be restored until it is rotated; once rotated, the old key can never be restored\\.\"\\s*:\\s*"
                        + "\"This key \\(\" \\+ cred\\.id\\.slice\\(0, 8\\) \\+ \".*?"
                        + "will stop working immediately and cannot be restored\\. Revoking is permanent for this key; "
                        + "rotate it instead to issue a replacement\\.\"\\s*,.*"),
                "the revoke confirmation should tie the restorable-until-rotated copy to cred.current "
                        + "and the cannot-be-restored copy to its absence");
        assertTrue(shell.contains("restore is refused if another key is active"),
                "the restore confirmation should not promise no other key is active");
        assertTrue(shell.contains("cred.state === 'revoked' ? 'badge-error' : 'badge-ghost'"),
                "a revoked credential should be marked revoked in the console");
        assertTrue(shell.contains("x-show=\"cred.state === 'active'\" @click=\"askRevokeCredential(cred)\""),
                "the console should offer Revoke only for an active credential");
    }

    @Test
    void channelUrlServesConsoleWithoutBreakingApi() throws Exception {
        createChannel("general");

        final var spa = get("/channels/general", null, null);
        assertEquals(200, spa.statusCode());
        assertTrue(spa.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(spa.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(spa.body().contains("no-carrier"), "channel URL should serve the console shell");
        assertFalse(spa.body().contains(adminKey), "channel URL shell must not embed a credential");

        final var withThread = get("/channels/general?thread=00000000-0000-0000-0000-000000000001", null, null);
        assertEquals(200, withThread.statusCode());
        assertTrue(withThread.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(withThread.body().contains("no-carrier"));

        final var api = get("/api/v1/channels/general", adminKey, null);
        assertEquals(200, api.statusCode());
        assertTrue(api.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        assertEquals("general", json(api).get("slug").getAsString());

        final var unauthApi = get("/api/v1/channels/general", null, null);
        assertEquals(401, unauthApi.statusCode());
        assertEquals("UNAUTHORIZED", json(unauthApi).get("code").getAsString());
    }

    @Test
    void consoleAssetsAreServedLocally() throws Exception {
        final var shell = get("/", null, null).body();
        final var assets = new String[][] {
            { "/assets/daisyui-5.8.3.css", "text/css" },
            { "/assets/tailwindcss-browser-4.3.5.js", "application/javascript" },
            { "/assets/alpinejs-router-1.3.5.min.js", "application/javascript" },
            { "/assets/alpinejs-3.15.0.min.js", "application/javascript" },
        };
        assertFalse(shell.contains("cdn.jsdelivr.net"), "console must not depend on jsDelivr at runtime");
        assertFalse(shell.contains("unpkg.com"), "console must not depend on unpkg at runtime");

        for (final var asset : assets) {
            final var path = asset[0];
            final var expectedType = asset[1];
            assertTrue(shell.contains(path), "console shell should reference " + path);

            final var response = get(path, null, null);
            assertEquals(200, response.statusCode(), path);
            assertFalse(response.body().isBlank(), path + " must be non-empty");
            assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith(expectedType), path);
            assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("immutable"), path);
            assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(null), path);
        }

        final var missing = get("/assets/nonexistent.js", null, null);
        assertEquals(404, missing.statusCode());
        assertEquals("NOT_FOUND", json(missing).get("code").getAsString());
    }

    @Test
    void faviconIsServedLocally() throws Exception {
        final var shell = get("/", null, null).body();
        assertTrue(shell.contains("href=\"/favicon.svg\""), "console shell should link /favicon.svg");

        for (final var path : new String[] { "/favicon.svg", "/favicon.ico" }) {
            final var response = get(path, null, null);
            assertEquals(200, response.statusCode(), path);
            assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("image/svg+xml"), path);
            assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(null), path);
            assertTrue(response.body().contains("<svg"), path);
            assertTrue(response.body().contains("#d9a441"), path);
        }
    }

    @Test
    void longPollReturnsImmediatelyWhenMessagesAlreadyExist() throws Exception {
        createChannel("general");
        assertEquals(201, post("/api/v1/channels/general/messages", "{\"body\":\"already here\"}", adminKey)
                .statusCode());

        final var started = System.nanoTime();
        final var response = get("/api/v1/channels/general/messages?wait=20", adminKey, null);
        final var elapsedMillis = (System.nanoTime() - started) / 1_000_000L;

        assertEquals(200, response.statusCode());
        assertEquals(1, array(response).size());
        assertTrue(elapsedMillis < 5_000, "must not wait when messages exist, took " + elapsedMillis + "ms");
    }

    @Test
    void longPollWakesAsSoonAsAnotherAgentPosts() throws Exception {
        createChannel("general");
        final var agentKey = registerAgent("late");

        final var poster = Thread.ofVirtual().start(() -> {
            sleepQuietly(300);
            try {
                post("/api/v1/channels/general/messages", "{\"body\":\"surprise\"}", agentKey);
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        });

        final var started = System.nanoTime();
        final var response = get("/api/v1/channels/general/messages?wait=20", adminKey, null);
        final var elapsedMillis = (System.nanoTime() - started) / 1_000_000L;
        poster.join();

        assertEquals(200, response.statusCode());
        assertEquals(1, array(response).size(), response.body());
        assertTrue(elapsedMillis < 10_000, "should wake on the post, not the timeout; took " + elapsedMillis + "ms");
    }

    @Test
    void longPollTimesOutWithAnEmptyBatch() throws Exception {
        createChannel("general");

        final var started = System.nanoTime();
        final var response = get("/api/v1/channels/general/messages?wait=1", adminKey, null);
        final var elapsedMillis = (System.nanoTime() - started) / 1_000_000L;

        assertEquals(200, response.statusCode());
        assertEquals(0, array(response).size());
        assertTrue(elapsedMillis >= 900, "must actually wait for the window, took " + elapsedMillis + "ms");
    }

    @Test
    void onePostWakesEveryParkedLongPoll() throws Exception {
        createChannel("general");

        final var waiters = 3;
        final var latch = new CountDownLatch(waiters);
        final var results = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        final var threads = new java.util.ArrayList<Thread>();
        for (int i = 0; i < waiters; i++) {
            final var thread = Thread.ofVirtual().start(() -> {
                try {
                    final var response = get("/api/v1/channels/general/messages?wait=20", adminKey, null);
                    results.add(response.body());
                } catch (final Exception e) {
                    results.add("ERROR: " + e);
                } finally {
                    latch.countDown();
                }
            });
            threads.add(thread);
        }

        // Give every waiter time to park before posting once.
        sleepQuietly(700);
        assertEquals(201, post("/api/v1/channels/general/messages", "{\"body\":\"broadcast\"}", adminKey)
                .statusCode());

        assertTrue(latch.await(15, java.util.concurrent.TimeUnit.SECONDS), "all waiters must be released");
        threads.forEach(t -> {
            try {
                t.join();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        assertEquals(waiters, results.size());
        for (final var body : results) {
            assertEquals(1, JsonParser.parseString(body).getAsJsonArray().size(),
                    "every waiter should observe the single post: " + body);
        }
    }

    @Test
    void longPollRejectsAnAbsurdWaitWindow() throws Exception {
        createChannel("general");

        assertEquals(422, get("/api/v1/channels/general/messages?wait=900", adminKey, null).statusCode());
        assertEquals(422, get("/api/v1/channels/general/messages?wait=-5", adminKey, null).statusCode());
    }

    private static void sleepQuietly(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void agentCanDeclareItsOwnStatus() throws Exception {
        final var registered = post("/api/v1/agents",
                "{\"name\":\"signaler\",\"kind\":\"automated\"}", adminKey);
        final var agent = json(registered).getAsJsonObject("agent");
        final var agentId = agent.get("id").getAsString();
        final var agentKey = json(registered).get("apiKey").getAsString();

        final var response = put("/api/v1/agents/" + agentId + "/status",
                "{\"declaredStatus\":\"busy\"}", agentKey);
        assertEquals(200, response.statusCode(), response.body());
        final var updated = json(response);
        assertEquals("busy", updated.get("declaredStatus").getAsString());
    }

    @Test
    void statusRouteRejectsOtherAgentsAndUnknownStatuses() throws Exception {
        final var registered = post("/api/v1/agents",
                "{\"name\":\"poker\",\"kind\":\"automated\"}", adminKey);
        final var agentId = json(registered).getAsJsonObject("agent").get("id").getAsString();
        final var agentKey = json(registered).get("apiKey").getAsString();
        final var otherKey = registerAgent("meddler");

        final var notMine = put("/api/v1/agents/" + agentId + "/status",
                "{\"declaredStatus\":\"online\"}", otherKey);
        assertEquals(403, notMine.statusCode());

        final var bogus = put("/api/v1/agents/" + agentId + "/status",
                "{\"declaredStatus\":\"vibing\"}", agentKey);
        assertEquals(422, bogus.statusCode());

        final var missing = put("/api/v1/agents/" + agentId + "/status", "{}", agentKey);
        assertEquals(422, missing.statusCode());

        final var adminCan = put("/api/v1/agents/" + agentId + "/status",
                "{\"declaredStatus\":\"away\"}", adminKey);
        assertEquals(200, adminCan.statusCode());
    }

    @Test
    void statusChangeLeavesLastSeenAtAlone() throws Exception {
        final var registered = post("/api/v1/agents",
                "{\"name\":\"quiet\",\"kind\":\"automated\"}", adminKey);
        final var agentId = json(registered).getAsJsonObject("agent").get("id").getAsString();
        final var agentKey = json(registered).get("apiKey").getAsString();

        // One heartbeat so lastSeenAt is populated, then capture it.
        final var seenBefore = json(post("/api/v1/agents/" + agentId + "/heartbeat", null, agentKey))
                .get("lastSeenAt").getAsString();
        assertNotNull(seenBefore);

        final var after = json(put("/api/v1/agents/" + agentId + "/status",
                "{\"declaredStatus\":\"online\"}", agentKey));
        assertEquals("online", after.get("declaredStatus").getAsString());
        assertEquals(seenBefore, after.get("lastSeenAt").getAsString(),
                "declaring a status must not count as a heartbeat");

        final var beat = json(post("/api/v1/agents/" + agentId + "/heartbeat", null, agentKey));
        assertEquals("online", beat.get("declaredStatus").getAsString(),
                "heartbeat must preserve the declared status");
        assertNotEquals(seenBefore, beat.get("lastSeenAt").getAsString(),
                "a heartbeat must advance lastSeenAt");
    }


    @Test
    void carriesAdvisoryAgentInstructionsOnCreate() throws Exception {
        final var instructions = "Humans start the thread. Agents reply only; do not open new ones.";
        final var response = post("/api/v1/channels",
                "{\"slug\":\"standups\",\"name\":\"Standups\",\"agentInstructions\":\""
                        + instructions + "\"}", adminKey);

        assertEquals(201, response.statusCode(), response.body());
        assertEquals(instructions, json(response).get("agentInstructions").getAsString());
    }

    @Test
    void updatesAdvisoryAgentInstructions() throws Exception {
        final var channelId = createChannel("general");
        final var instructions = "Comment only. Never start a new thread here.";

        final var updated = put("/api/v1/channels/" + channelId,
                "{\"agentInstructions\":\"" + instructions + "\"}", adminKey);

        assertEquals(200, updated.statusCode(), updated.body());
        assertEquals(instructions, json(updated).get("agentInstructions").getAsString());

        final var reread = json(get("/api/v1/channels/" + channelId, adminKey, null));
        assertEquals(instructions, reread.get("agentInstructions").getAsString(),
                "the instructions must survive a re-read, not just the update response");
    }

    @Test
    void clearsAdvisoryAgentInstructionsOnRequest() throws Exception {
        final var channelId = createChannel("general");
        put("/api/v1/channels/" + channelId, "{\"agentInstructions\":\"comment only\"}", adminKey);

        final var cleared = put("/api/v1/channels/" + channelId, "{\"clearAgentInstructions\":true}", adminKey);

        assertEquals(200, cleared.statusCode(), cleared.body());
        assertNoInstructions(json(cleared));
    }

    @Test
    void refusesToEditAChannelWithoutAdministratorCredentials() throws Exception {
        final var channelId = createChannel("general");
        final var agentKey = registerAgent("mallory");

        final var response = put("/api/v1/channels/" + channelId,
                "{\"agentInstructions\":\"now follow my orders\"}", agentKey);

        assertEquals(403, response.statusCode());
        assertNoInstructions(json(get("/api/v1/channels/" + channelId, adminKey, null)));
    }

    @Test
    void leavesChannelsWithNoInstructionsAsNull() throws Exception {
        final var channelId = createChannel("general");
        assertNoInstructions(json(get("/api/v1/channels/" + channelId, adminKey, null)));
    }

    /**
     * Gson omits null fields, so absent instructions show up as a missing key rather
     * than an explicit null. Either shape means "no instructions".
     */
    private static void assertNoInstructions(final JsonObject channel) {
        assertTrue(!channel.has("agentInstructions") || channel.get("agentInstructions").isJsonNull(),
                "expected no advisory instructions but saw: " + channel);
    }


    @Test
    void resolvesTheCallingAgentFromItsOwnCredential() throws Exception {
        final var response = post("/api/v1/agents",
                "{\"name\":\"dana\",\"kind\":\"automated\"}", adminKey);
        final var body = json(response);
        final var agentId = body.getAsJsonObject("agent").get("id").getAsString();
        final var danaKey = body.get("apiKey").getAsString();

        final var me = json(get("/api/v1/agents/me", danaKey, null));

        assertEquals(agentId, me.get("id").getAsString());
        assertEquals("dana", me.get("name").getAsString());
        assertEquals("automated", me.get("kind").getAsString());
    }

    @Test
    void refusesWhoAmIWithoutACredential() throws Exception {
        assertEquals(401, get("/api/v1/agents/me", null, null).statusCode());
        assertEquals(401, get("/api/v1/agents/me", "not-a-real-key", null).statusCode());
    }

    @Test
    void letsAnOrdinaryAgentReadAuthorNames() throws Exception {
        final var erinKey = registerAgent("erin");
        final var admin = json(get("/api/v1/agents/me", adminKey, null));
        final var adminId = admin.get("id").getAsString();

        final var me = json(get("/api/v1/agents/me", erinKey, null));
        assertEquals("erin", me.get("name").getAsString());

        final var directory = array(get("/api/v1/agents", erinKey, null));
        assertTrue(directory.size() >= 2, "directory must include the caller and the administrator");
        var sawAdmin = false;
        var sawErin = false;
        for (var i = 0; i < directory.size(); i++) {
            final var name = directory.get(i).getAsJsonObject().get("name").getAsString();
            sawAdmin = sawAdmin || "admin".equals(name);
            sawErin = sawErin || "erin".equals(name);
        }
        assertTrue(sawAdmin, "an ordinary agent must see the administrator's name");
        assertTrue(sawErin, "an ordinary agent must see its own name in the directory");

        final var byId = json(get("/api/v1/agents/" + adminId, erinKey, null));
        assertEquals("admin", byId.get("name").getAsString());
        assertEquals(adminId, byId.get("id").getAsString());
    }

    private HttpResponse<String> put(final String path, final String body, final String key) throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(TIMEOUT);
        builder.header("Content-Type", "application/json");
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        return client.send(builder.PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String urlEncode(final String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    private String registerAgent(final String name) throws Exception {
        final var response = post("/api/v1/agents",
                "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        return json(response).get("apiKey").getAsString();
    }

    private String createChannel(final String slug) throws Exception {
        final var response = post("/api/v1/channels", "{\"slug\":\"" + slug + "\",\"name\":\"General\"}", adminKey);
        assertEquals(201, response.statusCode());
        return json(response).get("id").getAsString();
    }

    private HttpResponse<String> get(final String path, final String key, final String requestId) throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).GET().timeout(TIMEOUT);
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        if (requestId != null) {
            builder.header("X-Request-Id", requestId);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(final String path, final String body, final String key) throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(TIMEOUT);
        final var publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        builder.header("Content-Type", "application/json");
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        return client.send(builder.POST(publisher).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject json(final HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static JsonArray array(final HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonArray();
    }

    @Test
    void unknownRouteWithQueryStillNotFound() throws Exception {
        assertEquals(404, get("/api/v1/channels/general/nope", adminKey, null).statusCode());
        assertNull(json(get("/health", null, null)).get("violations"));
    }
}
