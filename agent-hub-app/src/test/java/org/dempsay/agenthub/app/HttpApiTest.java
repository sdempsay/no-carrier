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
        assertTrue(root.body().contains("/api/v1/events"), "console should use the SSE events endpoint");
        assertTrue(root.body().contains("ssejs-2.8.0.min.js"), "console should load the vendored sse.js");
        assertFalse(root.body().contains("wait=25"), "console must not long-poll");
        assertFalse(root.body().contains("events?key="), "console must not pass its key in the events URL");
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
        assertFalse(shell.contains("setCredentialState(cred, 'active')"),
                "the console shell must not offer to restore a revoked credential");
        assertFalse(shell.contains("'Restore'"),
                "the console shell must not label any credential action Restore");
        assertTrue(shell.contains("cred.state === 'revoked' ? 'badge-error' : 'badge-ghost'"),
                "a revoked credential should be marked revoked in the console");
        assertTrue(shell.contains("x-show=\"cred.state === 'active'\" @click=\"askRevokeCredential(cred)\""),
                "the console should offer Revoke only for an active credential");
    }

    @Test
    void consoleDoesNotRefetchOverRestWhileSseDelivers() throws Exception {
        final var shell = get("/", null, null).body();

        // While the stream delivers, handlers apply events locally: no REST reads.
        final var onMessage = consoleFunction(shell, "    async onSseMessage(data) {", "\n    onSseAgent(data) {");
        assertTrue(onMessage.contains("noteUnreadMessage(msg, channelId)"),
                "a message event should update local unread state");
        assertFalse(onMessage.contains("loadUnread"), "a message event must not re-read unread");
        assertFalse(onMessage.contains("this.api("), "a message event must not REST-fetch");

        final var onUnread = consoleFunction(shell, "    onSseUnread(data) {", "\n    /* ---------- focus");
        assertFalse(onUnread.contains("loadUnread"), "an unread hint must not re-read unread");
        assertFalse(onUnread.contains("this.api("), "an unread hint must not REST-fetch");

        final var onChannel = consoleFunction(shell, "    onSseChannel(data) {", "\n    /* ---------- focus");
        assertTrue(onChannel.contains("parsed.removed"),
                "an id-only removal frame should drop the channel locally");
        assertTrue(onChannel.contains("channel.deleted || channel.archived"),
                "deleted/archived channel DTOs are tombstones that remove the list entry");
        assertFalse(onChannel.contains("this.api("), "a channel event must not REST-fetch");
        assertFalse(onChannel.contains("loadChannels"), "a channel event must not re-read the channel list");
        // A channel returning by upsert (unarchive/restore/re-grant) restores the
        // unread entry stashed when it left the list, re-filtered — no re-read, and
        // no badge lag until the next catch-up.
        assertTrue(onChannel.contains("this._removedChannelUnread[String(channel.id)]"),
                "a returning channel should consume its stashed unread entry");
        assertTrue(onChannel.contains("this._setUnreadEntry(channel.id, merged)"),
                "a returning channel should restore its stashed unread entry");
        assertEquals(2, countOccurrences(onChannel, "mergedById.set(m.id, m)"),
                "restoring a returning channel should union by message id in both loops (stash and live entry); a single occurrence would let the live-entry loop be deleted unnoticed");
        assertTrue(onChannel.contains("const liveEntry = (this.unreadChannels || []).find((c) => String(c.channelId) === String(channel.id));"),
                "restoring a returning channel should look up the live entry noted while it was removed");
        assertTrue(onChannel.contains("for (const m of (liveEntry && liveEntry.messages) || []) {"),
                "restoring a returning channel should iterate the live entry's messages into the union");
        final int stashUnionAt = onChannel.indexOf("for (const m of restored) mergedById.set(m.id, m);");
        final int liveUnionAt = onChannel.indexOf("for (const m of (liveEntry && liveEntry.messages) || []) {");
        assertTrue(stashUnionAt >= 0 && liveUnionAt > stashUnionAt,
                "the live entry should union after the stash, so the live copy wins on a duplicate id");
        assertEquals(2, countOccurrences(onChannel, "m.kind !== \"system\" && !m.archived && !m.suppressUnread"),
                "restored unread entries should re-pass the note-time exclusions in both restore loops (stash and live entry); a single occurrence would let the live-entry loop's filter be deleted unnoticed");
        final var removeChannel = consoleFunction(shell, "    _removeChannelLocally(channelId) {",
                "\n    onSseChannel(data) {");
        assertTrue(removeChannel.contains("this._removedChannelUnread[cid] = [...entry.messages];"),
                "removing a channel should stash its unread entry before clearing it");
        assertTrue(removeChannel.contains("entry.messages.length"),
                "a repeated removal with no live entry must not clobber the earlier stash with an empty one");
        assertTrue(removeChannel.contains("this._setUnreadEntry(cid, []);"),
                "removing a channel should still clear its live unread entry");
        assertTrue(shell.contains("onSseChannel(ev.data)"),
                "the stream should listen for channel events");

        final var onAgent = consoleFunction(shell, "    onSseAgent(data) {", "\n    onSseUnread(data) {");
        assertTrue(onAgent.contains("patchAgentInventory(agent, parsed.credentials)"),
                "an agent event should patch the admin inventory locally, credentials included");
        assertFalse(onAgent.contains("loadAgentInventory()"),
                "an agent event must not re-read the admin inventory");

        final var onReconnect = consoleFunction(shell, "    async onLiveReconnected() {", "\n    startSse() {");
        assertTrue(onReconnect.contains("noteUnreadMessage(m, id)"),
                "reconnect catch-up arrivals should update local unread state");

        // Local unread mirrors the server sweep exclusions, suppressUnread included.
        final var noteUnread = consoleFunction(shell, "    noteUnreadMessage(msg, channelId) {",
                "\n    // Local counterpart of a successful mark_read POST:");
        assertTrue(noteUnread.contains("msg.suppressUnread"),
                "suppress-unread messages must not count as unread locally");
        assertTrue(noteUnread.contains("const stashed = this._removedChannelUnread[cid];"),
                "a hidden (summary/archived/suppressed) note should consult the removed-channel stash");
        assertTrue(noteUnread.contains("this._removedChannelUnread[cid] = stashed.filter((m) => m.id !== msg.id);"),
                "a hidden note while the channel is removed should evict the stash copy too, so the stale pre-hide copy cannot resurrect on restore");
        final int hiddenBranchAt = noteUnread.indexOf("if (msg.kind === \"system\" || msg.archived || msg.suppressUnread) {");
        final int stashEvictAt = noteUnread.indexOf("this._removedChannelUnread[cid] = stashed.filter((m) => m.id !== msg.id);");
        final int replaceBranchAt = noteUnread.indexOf("messages.some((m) => m.id === msg.id)");
        assertTrue(hiddenBranchAt >= 0 && stashEvictAt > hiddenBranchAt && replaceBranchAt > stashEvictAt,
                "the stash eviction should run inside the hidden-message branch, before the already-counted replace branch");
        // Over the 100-per-channel bound the client keeps the oldest 100 (the
        // newest-first tail), matching the server sweep's slice.
        assertTrue(noteUnread.contains("msgs.slice(-100)"),
                "local unread should keep the oldest 100 per channel, like the server sweep");
        assertFalse(noteUnread.contains("msgs.slice(0, 100)"),
                "local unread must not keep the newest 100 while the sweep keeps the oldest");
        // Wire capabilities are a JSON array (ApiAgentDto.capabilities is List<String>),
        // parsed as such by agentCaps (which also tolerates a comma-separated string).
        final var agentCaps = consoleFunction(shell, "    agentCaps(a) {", "\n    hasCapability(cap) {");
        assertTrue(agentCaps.contains("Array.isArray(a.capabilities)"),
                "agentCaps should parse the wire capabilities array directly");
        final var patchInventory = consoleFunction(shell, "    patchAgentInventory(agent, credentials) {",
                "\n    inventoryLastSeen(a) {");
        assertTrue(patchInventory.contains("this.agentCaps(agent)"),
                "inventory roles should parse the wire capabilities via agentCaps");
        assertTrue(patchInventory.contains("Array.isArray(credentials)"),
                "credential states carried by an agent event should patch the inventory entry");
        assertFalse(patchInventory.contains("cur.roles.includes"),
                "a stale admin role from the last inventory load must not be retained");
        assertFalse(onReconnect.contains("loadUnread"),
                "reconnect catch-up must read unread once (in the open handler), not again");
        final var startSse = consoleFunction(shell, "    startSse() {", "\n    onSseUnauthorized() {");
        assertEquals(2, countOccurrences(startSse, "this.runSseCatchUp(link)"),
                "a reconnect open (and an uncovered first open after the load) must run the one catch-up");
        assertTrue(startSse.contains("this._sseFirstOpenReleasedWait = true;"),
                "an open releasing loadAll's bounded wait should record that it released it");
        assertTrue(startSse.contains("this._initialCatchUpOwed = true;"),
                "an uncovered first open landing mid-load should latch its catch-up, not drop it");
        assertFalse(shell.contains("_initialCatchUpLink"),
                "the latched catch-up must not capture its link at latch time: a mid-load restart supersedes it, so loadAll re-resolves the current link at fire time");
        assertTrue(shell.contains("_currentSseLink() {"),
                "the current SSE link should be re-resolvable at catch-up fire time");
        assertTrue(startSse.contains("this._sseOpenedSeq = seq;"),
                "a valid open should record its link seq, so fire time can tell an opened link from a restarted not-yet-opened one");
        final var currentLink = consoleFunction(shell, "    _currentSseLink() {",
                "\n    // Serialized in arrival order");
        assertTrue(currentLink.contains("if (!this._sseLinkSeq || this._sseOpenedSeq !== this._sseLinkSeq) return null;"),
                "a restarted link that has not opened yet must resolve null at fire time, so the next/current link's reconnect open runs the one catch-up instead of a second queued one");
        assertEquals(2, countOccurrences(shell, "this._sseOpenedSeq = 0;"),
                "the opened-seq record should reset on key change (saveKey and logout), alongside the opened-once flag");
        assertTrue(startSse.contains("_initialLoadPending"),
                "a mid-load uncovered first open should defer its catch-up until after snapshot/drain");
        assertFalse(startSse.contains("(!this._initialLoadPending && this._initialSnapshotDone)"),
                "coverage must not key on snapshotDone alone: a timed-out wait leaves a mid-load/first-after-failure gap");
        assertTrue(startSse.contains("if (!(this._initialLoadPending && this._initialCatchUpOwed))"),
                "a mid-load reconnect while a catch-up is latched must not queue a second catch-up task");
        assertEquals(2, countOccurrences(shell, "if (this.meIsAdmin()) await this.loadAgentInventory();"),
                "initial load and the catch-up directory read should await the wholesale inventory assignment (load + queued catch-up)");
        final var runCatchUp = consoleFunction(shell, "    runSseCatchUp(link) {", "\n    onSseUnauthorized() {");
        assertTrue(runCatchUp.contains("this.loadUnread({ force: true })"),
                "the (re)connect catch-up must force its one unread read");
        assertTrue(runCatchUp.contains("this.loadChannels()"),
                "the (re)connect catch-up must re-read the channel list once");
        // Every catch-up fetch runs inside the single queued task: firing
        // loadAgents/loadChannels beside the serialized chain let a stale wholesale
        // response land after (and erase) a live rename/create applied through it.
        final int queuedCatchUpAt = runCatchUp.indexOf("this.queueSseEvent(link, () => this._runCatchUpFetches());");
        final int agentsFetchAt = runCatchUp.indexOf("this.loadAgents(),");
        assertTrue(queuedCatchUpAt >= 0 && agentsFetchAt > queuedCatchUpAt,
                "catch-up fetches should run inside the queued task, after the queue call that schedules them");
        assertFalse(runCatchUp.substring(0, queuedCatchUpAt).contains("this.loadAgents()"),
                "runSseCatchUp must not fire directory fetches beside the serialized queue");
        assertFalse(runCatchUp.substring(0, queuedCatchUpAt).contains("this.loadChannels()"),
                "runSseCatchUp must not fire channel fetches beside the serialized queue");

        // Initial-load sequencing: the stream subscribes before the snapshot and events
        // arriving during the load are buffered, so load + first connect is one fetch set.
        final var loadAll = consoleFunction(shell, "    async loadAll() {",
                "\n    // Resolves when the stream first opens");
        final int subscribeAt = loadAll.indexOf("this.ensureLiveTransport()");
        final int snapshotAt = loadAll.indexOf("this.api(\"/api/v1/agents/me\")");
        assertTrue(subscribeAt >= 0 && snapshotAt > subscribeAt,
                "loadAll should subscribe the stream before its REST snapshot");
        assertTrue(loadAll.contains("this._drainBufferedSseEvents()"),
                "loadAll should drain buffered events after the snapshot lands");
        assertEquals(1, countOccurrences(loadAll, "if (this._initialCatchUpOwed) {"),
                "loadAll should fire a latched uncovered-first-open catch-up after drain");
        assertTrue(loadAll.contains("if (this._initialCatchUpOwed || this._sseOpenedOnce) {"),
                "loadAll's failure path should fire the catch-up for any open during the failed load, latched or wait-releasing, since the buffer was dropped and no snapshot landed");
        assertEquals(2, countOccurrences(loadAll, "this._currentSseLink()"),
                "both loadAll catch-up fires should re-resolve the current link at fire time, not a link captured at latch time");
        final int drainAt = loadAll.indexOf("this._drainBufferedSseEvents();");
        final int owedFireAt = loadAll.indexOf("this.runSseCatchUp(catchUpLink);");
        assertTrue(drainAt >= 0 && owedFireAt > drainAt,
                "the latched catch-up should be sequenced after the snapshot and the drained buffer");
        // The bounded wait records its own outcome: only an open releasing a
        // still-pending wait counts as released, and the timeout path clears the
        // resolver so a late open cannot claim release after the fact.
        final var awaitOpen = consoleFunction(shell, "    async _awaitFirstSseOpenOrTimeout() {",
                "\n    // Replay events buffered during the initial load");
        assertTrue(awaitOpen.contains("let timedOut = false;"),
                "the first-open wait should record whether the timeout won");
        assertTrue(awaitOpen.contains("this._sseFirstOpenResolve = null;"),
                "a timed-out wait should clear the pending resolver so a late open sees it as not released by that open");
        assertTrue(awaitOpen.contains("this._sseFirstOpenReleasedWait = false;"),
                "a timed-out (or error-released) wait must not count as released by an open");
        // Drain-after-initial-page must hold on the router redirect branch too:
        // syncFromRouter returns the target load there instead of relying on the
        // watcher-triggered re-sync nobody awaits.
        final var syncRouter = consoleFunction(shell, "    syncFromRouter() {",
                "\n    /* ---------- channels / messages ---------- */");
        assertEquals(2, countOccurrences(syncRouter, "return this._channelLoadPromise;"),
                "the redirect and routed branches should return the channel load loadAll awaits before draining");
        assertEquals(2, countOccurrences(syncRouter, "_channelLoadPromise = this.setChannel("),
                "syncFromRouter should record each load it starts so a watcher-started load is the one returned");
        final var queueSse = consoleFunction(shell, "    queueSseEvent(link, fn) {",
                "\n    async onSseMessage(data) {");
        assertTrue(queueSse.contains("this._bufferedSseEvents.push"),
                "events arriving during the initial load should be buffered, not applied");
        assertTrue(queueSse.contains("_initialLoadPending"),
                "buffering should be keyed on the initial load still being pending");

        // Applying a catch-up snapshot merges instead of wholesale-replacing
        // it: forcing loadUnread on every reconnect open
        // must not overwrite a message noted locally via SSE while the GET
        // was in flight and absent from its snapshot. Only arrivals after
        // the fetch started merge back, and only while they still pass the
        // noteUnreadMessage exclusions — pre-existing local entries trust
        // the snapshot, so legitimately excluded ones are not resurrected.
        // Snapshot entries are likewise filtered against the current local
        // read cursor at apply time, so an entry read during the flight
        // (whose snapshot was computed before the mark landed) does not
        // resurrect through the snapshot itself.
        final var loadUnread = consoleFunction(shell, "    async loadUnread(options) {",
                "\n    async markRead(channel, upTo) {");
        assertTrue(loadUnread.contains("const localAtFetchStart = new Set();"),
                "loadUnread should record the local unread ids present at fetch start");
        assertTrue(loadUnread.contains("localAtFetchStart.has(cid + \"|\" + m.id)"),
                "only locally-noted entries absent at fetch start should merge back");
        assertFalse(loadUnread.contains("this.unreadChannels = res && res.channels"),
                "loadUnread must not wholesale-replace local unread with the snapshot");
        assertTrue(loadUnread.contains("this.unreadChannels = mergedChannels"),
                "loadUnread should apply the merged snapshot, not the raw snapshot");
        assertTrue(loadUnread.contains("m.kind === \"system\" || m.archived || m.suppressUnread"),
                "a preserved entry must still pass the system/archived/suppress-unread exclusions");
        assertTrue(loadUnread.contains("this._unreadKey(m) <= readKey"),
                "a preserved entry must still pass the local read-cursor exclusion");
        assertTrue(loadUnread.contains("mergedByChannel.get(cid)"),
                "preserved entries should merge into their snapshot channel");
        assertTrue(loadUnread.contains("mergedChannels.reduce"),
                "the unread total should be recomputed from the merged channels");
        assertTrue(loadUnread.contains(
                        "const snapshotReadKey = cid ? this._unreadReadCursorByChannel[cid] : null;"),
                "snapshot entries should be filtered against the current local read cursor");
        assertTrue(loadUnread.contains("!snapshotReadKey || this._unreadKey(m) > snapshotReadKey"),
                "snapshot entries at/below the read cursor should drop, no-cursor channels untouched");
        assertTrue(loadUnread.contains("messages: snapshotMessages"),
                "applied snapshot channels should carry the read-cursor-filtered messages");
        // Capture-before-first-await, as source positions in the slice: the
        // local ids are recorded before the fetch task is created, so an
        // arrival noted during the flight is never a fetch-start entry.
        final int captureAt = loadUnread.indexOf("const localAtFetchStart = new Set();");
        final int taskAt = loadUnread.indexOf("const task = (async () => {");
        final int fetchAt = loadUnread.indexOf("await this.api(\"/api/v1/agents/me/unread?limit=100\")");
        assertTrue(captureAt >= 0 && taskAt > captureAt && fetchAt > taskAt,
                "loadUnread should capture local unread ids before its fetch task");
        final int snapshotFilterAt = loadUnread.indexOf("const snapshotReadKey =");
        final int mergedAt = loadUnread.indexOf("this.unreadChannels = mergedChannels");
        assertTrue(fetchAt >= 0 && snapshotFilterAt > fetchAt && mergedAt > snapshotFilterAt,
                "snapshot entries should be cursor-filtered after the fetch, before applying merged channels");
        assertEquals(2, countOccurrences(loadUnread, "if (gen !== this._unreadGen) return;"),
                "the latest-only generation guard should cover success and failure alike");
        assertTrue(loadUnread.contains("return true;"),
                "an applied unread snapshot should resolve true so a forced caller can tell success from failure");
        assertTrue(loadUnread.contains("return await task;"),
                "loadUnread should propagate the fetch task's outcome to forced callers");

        // Mark-read stays a POST. A known upTo target prunes local unread
        // only (thread-open/arrival and own-send marks never re-read), but a
        // prune that could not advance to an exact cursor — the null-upTo
        // mark-channel-read form and the target-not-found fallback, which
        // knows no key — must supersede any in-flight snapshot with one
        // forced re-read instead of trusting that local cursor. Mark-all is
        // the same case across every channel, so it also forces one
        // superseding re-read after clearing locally. The null/mark-all
        // prunes must not exceed the server cursor for during-flight notes:
        // the server sets its cursor from the newest message loaded when it
        // processed the POST, so whether an arrival noted while the POST was
        // in flight was loaded by then (hence read server-side) or not (hence
        // genuinely unread) cannot be told from note-vs-processing timing
        // alone — a delayed delivery can be noted after processing yet have
        // been loaded before it — yet the old prune swept it into the local
        // cursor (newest local entry) and cleared it before the forced fetch
        // started, so the snapshot filter dropped it permanently. Both
        // superseding marks therefore capture local unread
        // ids/newest key BEFORE the POST, remove only those captured ids, and
        // advance the cursor only to the captured newest key; during-flight
        // arrivals survive the prune, are present at the forced fetch's start,
        // and are judged by its server-consistent snapshot.
        final var pruneUnread = consoleFunction(shell, "    pruneUnreadThrough(channel, upTo, capturedBeforeMark) {",
                "\n    // Mark-all counterpart of the null prune above:");
        assertTrue(pruneUnread.contains("messages.filter((m) => !captured.ids.has(m.id))"),
                "the null-upTo prune should remove only ids captured before the POST");
        assertTrue(pruneUnread.contains("this._noteReadCursorKey(cid, captured.newestKey)"),
                "the null-upTo cursor should cap at the newest pre-POST captured key");
        assertFalse(pruneUnread.contains("let newest = null;"),
                "the null-upTo prune must not derive its cursor from the post-flight local list");
        assertFalse(pruneUnread.contains("this._setUnreadEntry(cid, []);"),
                "the null-upTo prune must not clear arrivals noted during the POST flight");
        assertEquals(3, countOccurrences(pruneUnread, "return false;"),
                "only a known-target prune may report an exact cursor (no-channel, null-upTo, and unknown-target all return false)");
        assertEquals(1, countOccurrences(pruneUnread, "return true;"),
                "only the known-target prune should report an exact cursor");
        assertTrue(pruneUnread.contains("messages.filter((m) => m.id !== upTo)"),
                "the target-not-found fallback should still drop the target by id locally");
        assertFalse(pruneUnread.contains("if (target) this._noteReadCursor(cid, target);"),
                "a target without createdAt must not poison the read cursor with a keyless entry");
        final int nullPruneAt = pruneUnread.indexOf("messages.filter((m) => !captured.ids.has(m.id))");
        final int targetLookupAt = pruneUnread.indexOf("let target =");
        assertTrue(nullPruneAt >= 0 && targetLookupAt > nullPruneAt,
                "the null-upTo branch should prune before any target lookup");

        final var clearUnread = consoleFunction(shell, "    clearUnreadLocally(capturedBeforeMark) {",
                "\n    // Snapshot local unread state BEFORE a mark POST is sent:");
        assertTrue(clearUnread.contains("(c.messages || []).filter((m) => !captured.ids.has(m.id))"),
                "mark-all's clear should remove only ids captured before the POST");
        assertTrue(clearUnread.contains("this._noteReadCursorKey(cid, captured.newestKey)"),
                "mark-all's cursors should cap at the newest pre-POST captured key per channel");
        assertFalse(clearUnread.contains("let newest = null;"),
                "mark-all's clear must not derive cursors from the post-flight local list");
        assertFalse(clearUnread.contains("this.unreadChannels = [];"),
                "mark-all's clear must not wipe arrivals noted during the POST flight");

        final var captureBeforeMark = consoleFunction(shell, "    _captureUnreadBeforeMark(channel) {",
                "\n    // Unread REST reads:");
        assertTrue(captureBeforeMark.contains("captured.set(entryCid, { ids, newestKey })"),
                "the pre-POST capture should record ids and newest key per channel");
        assertTrue(captureBeforeMark.contains("ids.add(m.id)"),
                "the pre-POST capture should record the locally present unread ids");

        final var markRead = consoleFunction(shell, "    async markRead(channel, upTo) {",
                "\n    markThreadRead(topicId) {");
        assertTrue(markRead.contains("const capturedBeforeMark = this._captureUnreadBeforeMark(channel);"),
                "mark-read should capture local unread before its POST");
        assertTrue(markRead.contains("const cursorKnown = this.pruneUnreadThrough(channel, upTo, capturedBeforeMark);"),
                "mark-read should prune local unread state and learn whether the cursor is exact");
        assertTrue(markRead.contains("if (!upTo || !cursorKnown) await this.loadUnread({ force: true });"),
                "an explicit null-upTo or unknown-target mark should supersede with one forced re-read");
        assertEquals(1, countOccurrences(markRead, "this.loadUnread("),
                "known-target marks must not re-read unread; only the unknown-cursor branch may force one");
        assertFalse(markRead.contains("while post-start arrivals still merge back"),
                "mark-read must not overclaim that post-mark arrivals merge back (the pre-POST capture is what preserves them)");
        final int markReadCaptureAt = markRead.indexOf("const capturedBeforeMark = this._captureUnreadBeforeMark(channel);");
        final int markReadPostAt = markRead.indexOf("await this.api(\"/api/v1/agents/me/mark_read\"");
        assertTrue(markReadCaptureAt >= 0 && markReadPostAt > markReadCaptureAt,
                "mark-read should capture local unread before sending its POST");
        final int pruneAt = markRead.indexOf("const cursorKnown = this.pruneUnreadThrough(channel, upTo, capturedBeforeMark);");
        final int supersedeAt = markRead.indexOf("if (!upTo || !cursorKnown) await this.loadUnread({ force: true });");
        assertTrue(pruneAt >= 0 && supersedeAt > pruneAt,
                "the local prune should land before the superseding re-read is forced");

        final var markAll = consoleFunction(shell, "    async markAllRead() {", "\n    rootsFiltered() {");
        assertTrue(markAll.contains("const capturedBeforeMark = this._captureUnreadBeforeMark(null);"),
                "mark-all-read should capture local unread for every channel before its POST");
        assertTrue(markAll.contains("this.clearUnreadLocally(capturedBeforeMark);"),
                "mark-all-read should clear only the pre-POST captured ids locally");
        assertTrue(markAll.contains("await this.loadUnread({ force: true });"),
                "mark-all-read should supersede any in-flight snapshot with one forced re-read");
        assertTrue(markAll.contains("const unreadRefreshed = await this.loadUnread({ force: true });"),
                "mark-all-read should learn whether its superseding re-read applied a snapshot");
        assertTrue(markAll.contains(
                        "unreadRefreshed ? \"Marked all read.\" : \"Marked all read, but couldn't refresh unread.\""),
                "mark-all-read should not preview a clean all-read when the forced re-read failed");
        assertEquals(1, countOccurrences(markAll, "this.loadUnread("),
                "mark-all-read should force exactly one superseding re-read");
        assertFalse(markAll.contains("nor drops post-mark arrivals (they merge"),
                "mark-all-read must not overclaim that post-mark arrivals merge back (the pre-POST capture is what preserves them)");
        final int markAllCaptureAt = markAll.indexOf("const capturedBeforeMark = this._captureUnreadBeforeMark(null);");
        final int markAllPostAt = markAll.indexOf("await this.api(\"/api/v1/agents/me/mark_read\"");
        assertTrue(markAllCaptureAt >= 0 && markAllPostAt > markAllCaptureAt,
                "mark-all-read should capture local unread before sending its POST");
        final int clearAt = markAll.indexOf("this.clearUnreadLocally(capturedBeforeMark);");
        final int markAllForceAt = markAll.indexOf("await this.loadUnread({ force: true });");
        final int markAllPreviewAt = markAll.indexOf("this.previewAction(unreadRefreshed ?");
        assertTrue(clearAt >= 0 && markAllForceAt > clearAt && markAllPreviewAt > markAllForceAt,
                "mark-all-read should clear locally, supersede, then confirm");

        // Focus regain: dead transport recovers, healthy stream only after the
        // documented five-minute background with no SSE event meanwhile.
        final var onRegain = consoleFunction(shell, "    onPaneRegain() {", "\n    /* ---------- threads");
        assertTrue(onRegain.contains("liveTransportHealthy()"), "regain should check transport health");
        assertTrue(onRegain.contains("startPoll()"), "regain should recover a dead transport");
        assertTrue(onRegain.contains("_staleBackgroundMs"), "regain should apply the stale-background condition");
        assertTrue(onRegain.contains("_paneSseEventWhileBackgrounded"),
                "regain should require no SSE event while backgrounded");
        assertTrue(onRegain.contains("const catchUpLink = this._currentSseLink();"),
                "the stale-regain catch-up should resolve its link through _currentSseLink, so a not-yet-opened restarted link defers to the next/current link's reconnect open instead of double-fetching");
        assertTrue(onRegain.contains("if (catchUpLink) this.runSseCatchUp(catchUpLink);"),
                "the stale-regain catch-up should run the one queued catch-up task on the resolved link, like a reconnect open");
        assertFalse(onRegain.contains("{ gen: this.streamGen, seq: this._sseLinkSeq }"),
                "stale regain must not build its link manually, bypassing the opened check");
        assertFalse(onRegain.contains("this.loadUnread("),
                "stale regain must not fire unread beside the queue (the queued task forces its one read)");
        assertFalse(onRegain.contains("this.loadChannels()"),
                "stale regain must not fire channel fetches beside the queue (the queued task re-reads once)");

        // The only remaining unread/agents reads are initial load, the one
        // queued catch-up task (shared by reconnect opens, uncovered first
        // opens, and stale regain), the superseding re-read after an explicit
        // mark whose local prune could not prove an exact cursor (markRead's
        // null/unknown branch and markAllRead), and explicit settings actions;
        // the trailing-edge unread refetch is gone. The queued catch-up and
        // both superseding marks force their read so it cannot be coalesced
        // away against a snapshot younger than the coalesce window.
        assertEquals(4, countOccurrences(shell, "this.loadUnread("),
                "unread should be read only on initial load, the queued catch-up, and unknown-cursor marks");
        assertEquals(3, countOccurrences(shell, "this.loadUnread({ force: true })"),
                "the queued catch-up and each superseding mark should force their unread read");
        assertEquals(4, countOccurrences(shell, "this.loadAgents()"),
                "agents should be read only in the queued catch-up and explicit settings actions");
        assertEquals(1, countOccurrences(shell, "this.loadChannels()"),
                "channels should be read only in the queued catch-up (initial load reads its snapshot inline)");
        final var loadChannels = consoleFunction(shell, "\n    // Channel-list counterpart of loadAgents:",
                "\n    async loadAgentInventory() {");
        assertFalse(loadChannels.contains("explicit"), "loadChannels should not claim explicit settings actions read it");
        assertFalse(loadChannels.contains("settings actions"), "loadChannels is read only on catch-up, not by settings actions");
        assertFalse(shell.contains("_scheduleUnreadTrailing"), "no trailing unread refetch may be scheduled");
        assertFalse(shell.contains("_unreadTrailingTimer"), "no trailing unread timer may exist");
        assertTrue(shell.contains("_staleBackgroundMs: 300000"), "the stale-background bound should be five minutes");
        assertTrue(shell.contains("noteUnreadMessage(msg, channelId)"),
                "the console should maintain unread state from message events");
        assertTrue(shell.contains("patchAgentInventory(agent, parsed.credentials)"),
                "the console should patch the admin inventory from agent events");
    }

    private static String consoleFunction(final String shell, final String startMarker, final String endMarker) {
        final int start = shell.indexOf(startMarker);
        assertTrue(start >= 0, "console function should exist: " + startMarker);
        final int end = shell.indexOf(endMarker, start);
        assertTrue(end > start, "console function should end after its start: " + startMarker);
        return shell.substring(start, end);
    }

    private static int countOccurrences(final String text, final String needle) {
        int count = 0;
        int from = 0;
        while (true) {
            final int at = text.indexOf(needle, from);
            if (at < 0) {
                return count;
            }
            count++;
            from = at + needle.length();
        }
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
