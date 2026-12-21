package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code GET /api/v1/events} against a real server on an ephemeral port:
 * authentication, cursor catch-up replay, live message/agent/unread events, and disconnect
 * cleanup of the subscription.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
class SseApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration AWAIT = Duration.ofSeconds(10);

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
    private final List<SseConnection> connections = new ArrayList<>();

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
        for (final var connection : connections) {
            connection.close();
        }
        connections.clear();
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void missingAndWrongKeysAndBadParametersAreRejectedBeforeStreaming() throws Exception {
        createChannel("general", "public");

        final var noKey = get("/api/v1/events?channel=general", null);
        assertEquals(401, noKey.statusCode());
        assertEquals("UNAUTHORIZED", json(noKey).get("code").getAsString());

        final var wrongKey = get("/api/v1/events?channel=general", "not-the-key");
        assertEquals(401, wrongKey.statusCode());
        assertEquals("UNAUTHORIZED", json(wrongKey).get("code").getAsString());

        // No channel parameter is the global form, not an error: it subscribes to every
        // readable channel (covered in depth by the global-stream tests below).
        try (final var global = connect("/api/v1/events", adminKey, null)) {
            assertEquals(200, global.statusCode());
            global.awaitLineContaining(": connected");
        }

        final var unknownChannel = get("/api/v1/events?channel=nope", adminKey);
        assertEquals(404, unknownChannel.statusCode());

        final var malformedAfter = get("/api/v1/events?channel=general&after=not-a-cursor", adminKey);
        assertEquals(422, malformedAfter.statusCode());
        assertEquals("VALIDATION_FAILED", json(malformedAfter).get("code").getAsString());
    }

    @Test
    void privateChannelStreamRequiresReadAccess() throws Exception {
        createChannel("vault", "private");
        final var bobKey = registerAgent("bob");

        final var bob = get("/api/v1/events?channel=vault", bobKey);
        assertEquals(403, bob.statusCode());
        assertEquals("FORBIDDEN", json(bob).get("code").getAsString());
    }

    @Test
    void queryKeyAloneIsRejectedBearerHeaderRequired() throws Exception {
        createChannel("general", "public");

        // ?key= alone never authenticates, on either form, even with a valid key in the URL.
        final var globalQuery = get("/api/v1/events?key=" + adminKey, null);
        assertEquals(401, globalQuery.statusCode());
        assertEquals("UNAUTHORIZED", json(globalQuery).get("code").getAsString());

        final var scopedQuery = get("/api/v1/events?channel=general&key=" + adminKey, null);
        assertEquals(401, scopedQuery.statusCode());
        assertEquals("UNAUTHORIZED", json(scopedQuery).get("code").getAsString());

        // A wrong bearer header does not fall back to a valid ?key= either.
        final var wrongHeader = get("/api/v1/events?key=" + adminKey, "not-the-key");
        assertEquals(401, wrongHeader.statusCode());
        assertEquals("UNAUTHORIZED", json(wrongHeader).get("code").getAsString());

        // The bearer header (what the console's sse.js transport sends) streams fine.
        try (final var stream = connect("/api/v1/events?channel=general", adminKey, null)) {
            assertEquals(200, stream.statusCode());
            assertTrue(stream.headers().firstValue("Content-Type").orElse("")
                    .startsWith("text/event-stream"));
            stream.awaitLineContaining(": connected");
            postMessage("general", "via-header-marker", adminKey);
            stream.awaitLineContaining("via-header-marker");
        }
    }

    @Test
    void replayFromCursorThenLiveMessagesInOrder() throws Exception {
        createChannel("general", "public");
        final var first = postMessage("general", "first-marker", adminKey);
        final var second = postMessage("general", "second-marker", adminKey);

        try (final var stream = connect(
                "/api/v1/events?channel=general&after=" + first.get("cursor").getAsString(), adminKey, null)) {
            stream.awaitLineContaining("second-marker");
            assertFalse(stream.contains("first-marker"),
                    "replay must start after the supplied cursor: " + stream.lines());

            postMessage("general", "third-marker", adminKey);
            stream.awaitLineContaining("third-marker");
            final var bodies = messageBodies(stream.lines());
            assertEquals(List.of("second-marker", "third-marker"), bodies);
        }

        // The browser's automatic reconnect carries no fresh after parameter; it sends the last
        // message cursor it received as Last-Event-ID, and replay resumes from there.
        try (final var reconnected = connect("/api/v1/events?channel=general", adminKey,
                second.get("cursor").getAsString())) {
            reconnected.awaitLineContaining("third-marker");
            assertFalse(reconnected.contains("second-marker"),
                    "Last-Event-ID replay must not repeat earlier messages: " + reconnected.lines());
            assertEquals(List.of("third-marker"), messageBodies(reconnected.lines()));
        }

        // A native reconnect can also carry the stale construction-time after alongside a
        // newer Last-Event-ID; Last-Event-ID wins, so second-marker (already received) is
        // not replayed again even though the stale after precedes it.
        try (final var staleAfter = connect("/api/v1/events?channel=general&after="
                + first.get("cursor").getAsString(), adminKey, second.get("cursor").getAsString())) {
            staleAfter.awaitLineContaining("third-marker");
            assertFalse(staleAfter.contains("second-marker"),
                    "Last-Event-ID must win over a stale after: " + staleAfter.lines());
            assertEquals(List.of("third-marker"), messageBodies(staleAfter.lines()));
        }
    }

    @Test
    void liveAndReplayedMessagesDeliverTheirTombstones() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");

        // Live path: the message arrives on the stream, then its author retracts it. The
        // tombstone is a new version of an already-sent id, so the dedupe must let it through
        // (the (createdAt, id) cursor never moves, so replay could never rescue it).
        try (final var stream = connect("/api/v1/events?channel=general", adminKey, null)) {
            stream.awaitLineContaining(": connected");
            final var posted = postMessage("general", "live-tombstone-marker", bobKey);
            stream.awaitLineContaining("live-tombstone-marker");

            final var retracted = post("/api/v1/messages/" + posted.get("id").getAsString() + "/retract",
                    "{}", bobKey);
            assertEquals(200, retracted.statusCode(), retracted.body());
            final var tombstone = stream.awaitLineContainingAll(posted.get("id").getAsString(),
                    "\"deleted\":true");
            assertTrue(tombstone.contains("\"removal\":\"retracted\""), tombstone);
            assertTrue(tombstone.contains("\"body\":\"\""), tombstone);
        }

        // Replay path: the message is sent by the catch-up replay, then retracted live.
        final var replayed = postMessage("general", "replayed-tombstone-marker", bobKey);
        try (final var stream = connect("/api/v1/events?channel=general", adminKey, null)) {
            stream.awaitLineContaining("replayed-tombstone-marker");

            final var retracted = post("/api/v1/messages/" + replayed.get("id").getAsString() + "/retract",
                    "{}", bobKey);
            assertEquals(200, retracted.statusCode(), retracted.body());
            final var tombstone = stream.awaitLineContainingAll(replayed.get("id").getAsString(),
                    "\"deleted\":true");
            assertTrue(tombstone.contains("\"removal\":\"retracted\""), tombstone);
        }
    }

    @Test
    void replayedRestoredMessageCarriesSuppressUnreadOnTheWire() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var grant = put("/api/v1/agents/" + agentId(bobKey) + "/capabilities",
                "{\"capabilities\":[\"archive\"]}", adminKey);
        assertEquals(200, grant.statusCode(), grant.body());

        final var anchor = postMessage("general", "anchor-marker", adminKey);
        final var restored = postMessage("general", "restored-marker", bobKey);
        assertFalse(restored.get("suppressUnread").getAsBoolean(),
                "a fresh message must carry suppressUnread=false on the wire");

        final var archived = post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"" + restored.get("id").getAsString() + "\"],\"inactiveDays\":0}", bobKey);
        assertEquals(200, archived.statusCode(), archived.body());
        final var unarchived = post("/api/v1/channels/general/threads/unarchive",
                "{\"threadIds\":[\"" + restored.get("id").getAsString() + "\"]}", bobKey);
        assertEquals(200, unarchived.statusCode(), unarchived.body());

        // Scoped replay after the anchor re-delivers the restored thread: archived is back to
        // false, but suppressUnread stayed set at archive time and must ride the SSE wire form
        // (shared toApiMessage) so the console mirror cannot readmit it as unread.
        try (final var stream = connect(
                "/api/v1/events?channel=general&after=" + anchor.get("cursor").getAsString(), adminKey, null)) {
            final var line = stream.awaitLineContainingAll("restored-marker", "\"suppressUnread\":true");
            assertTrue(line.contains("\"archived\":false"), line);
        }
    }

    @Test
    void losingSubscribedChannelMembershipClosesAnIdleStream() throws Exception {
        createChannel("vault", "private");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);
        final var added = put("/api/v1/channels/vault/members/" + bobId, "{\"role\":\"member\"}", adminKey);
        assertEquals(201, added.statusCode(), added.body());

        try (final var stream = connect("/api/v1/events?channel=vault", bobKey, null)) {
            stream.awaitLineContaining(": connected");
            assertEquals(1, runtime.sseHub().subscriberCount());

            final var removed = delete("/api/v1/channels/vault/members/" + bobId, adminKey);
            assertEquals(200, removed.statusCode(), removed.body());
            // Idle: no hint for the subscribed channel follows the removal, so only the
            // heartbeat-cadence recheck can close the stream (and release its wake watch).
            awaitSubscriberCount(0, Duration.ofSeconds(25));
        }
    }

    @Test
    void revokingTheStreamCredentialClosesAnIdleStream() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);

        try (final var stream = connect("/api/v1/events?channel=general", bobKey, null)) {
            stream.awaitLineContaining(": connected");
            assertEquals(1, runtime.sseHub().subscriberCount());

            final var revoked = put("/api/v1/agents/" + bobId + "/credentials/" + credentialIdOf(bobId),
                    "{\"state\":\"revoked\"}", adminKey);
            assertEquals(200, revoked.statusCode(), revoked.body());
            assertEquals(401, get("/api/v1/agents/me", bobKey).statusCode());
            // Public channel access alone would keep this stream fed; only the credential
            // recheck on the heartbeat cadence closes it.
            awaitSubscriberCount(0, Duration.ofSeconds(25));
        }
    }

    @Test
    void anAgentEventClosesAStreamWhoseSubscriberWasSuspended() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);

        try (final var stream = connect("/api/v1/events?channel=general", bobKey, null)) {
            stream.awaitLineContaining(": connected");

            final var suspended = put("/api/v1/agents/" + bobId + "/lifecycle",
                    "{\"lifecycleState\":\"suspended\"}", adminKey);
            assertEquals(200, suspended.statusCode(), suspended.body());
            // The suspension itself publishes an agent event; delivering it rechecks access
            // and closes well before the next heartbeat-cadence recheck would.
            awaitSubscriberCount(0, Duration.ofSeconds(8));
        }
    }

    @Test
    void agentEventsCarryTheChangedAgentWithoutAPoll() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);

        try (final var stream = connect("/api/v1/events?channel=general", adminKey, null)) {
            stream.awaitLineContaining(": connected");

            final var status = put("/api/v1/agents/" + bobId + "/status",
                    "{\"declaredStatus\":\"busy\"}", bobKey);
            assertEquals(200, status.statusCode(), status.body());
            final var agentLine = stream.awaitLineContaining("\"declaredStatus\":\"busy\"");
            assertTrue(agentLine.contains(bobId), agentLine);

            registerAgent("carol");
            stream.awaitLineContaining("\"name\":\"carol\"");
        }
    }

    @Test
    void channelCrudSyncsLiveToSecondConsoles() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");

        try (final var bob = connect("/api/v1/events", bobKey, null);
                final var admin = connect("/api/v1/events", adminKey, null)) {
            bob.awaitLineContaining(": connected");
            admin.awaitLineContaining(": connected");

            // Create: a second console learns the channel exists with no REST re-read.
            final var created = post("/api/v1/channels",
                    "{\"slug\":\"newchan\",\"name\":\"New Chan\",\"visibility\":\"public\"}", adminKey);
            assertEquals(201, created.statusCode(), created.body());
            final var channelId = json(created).get("id").getAsString();
            bob.awaitLineContainingAll("\"slug\":\"newchan\"", "\"name\":\"New Chan\"", channelId);
            admin.awaitLineContainingAll("\"slug\":\"newchan\"");

            // Edit: display name, then agent instructions.
            final var renamedDisplay = put("/api/v1/channels/" + channelId,
                    "{\"name\":\"Renamed Chan\"}", adminKey);
            assertEquals(200, renamedDisplay.statusCode(), renamedDisplay.body());
            bob.awaitLineContainingAll("\"name\":\"Renamed Chan\"", channelId);

            final var instructions = put("/api/v1/channels/" + channelId,
                    "{\"agentInstructions\":\"be brief\"}", adminKey);
            assertEquals(200, instructions.statusCode(), instructions.body());
            bob.awaitLineContainingAll("be brief", channelId);

            // Slug rename syncs by id.
            final var slugRename = post("/api/v1/channels/" + channelId + "/rename",
                    "{\"slug\":\"newer-chan\"}", adminKey);
            assertEquals(200, slugRename.statusCode(), slugRename.body());
            bob.awaitLineContainingAll("\"slug\":\"newer-chan\"", channelId);

            // Archive is a tombstone for the channel list; unarchive restores the entry.
            assertEquals(200, post("/api/v1/channels/" + channelId + "/archive", "{}", adminKey).statusCode());
            bob.awaitLineContainingAll("\"archived\":true", channelId);
            assertEquals(200, post("/api/v1/channels/" + channelId + "/unarchive", "{}", adminKey).statusCode());
            bob.awaitLineContainingAll("\"archived\":false", channelId);

            // Public to private: an administrator still gets the DTO; bob, who held the public
            // channel in his list, gets an id-only removal with no slug or other fields.
            final var visibility = put("/api/v1/channels/" + channelId + "/visibility",
                    "{\"visibility\":\"private\"}", adminKey);
            assertEquals(200, visibility.statusCode(), visibility.body());
            admin.awaitLineContainingAll("\"visibility\":\"private\"", "\"slug\":\"newer-chan\"");
            final var removal = bob.awaitLineContainingAll("\"removed\":true", channelId);
            assertFalse(removal.contains("newer-chan"),
                    "the removal frame must carry the id only: " + removal);

            // Delete and restore sync as DTO tombstones to readers (here: the administrator).
            assertEquals(200, delete("/api/v1/channels/" + channelId, adminKey).statusCode());
            admin.awaitLineContainingAll("\"deleted\":true", channelId);
            assertEquals(200, post("/api/v1/channels/" + channelId + "/restore", "{}", adminKey).statusCode());
            admin.awaitLineContainingAll("\"deleted\":false", channelId);
        }
    }

    @Test
    void privateChannelCreateGrantAndRevokeSyncOnlyToMembers() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);
        final var carolKey = registerAgent("carol");

        try (final var bob = connect("/api/v1/events", bobKey, null);
                final var carol = connect("/api/v1/events", carolKey, null)) {
            bob.awaitLineContaining(": connected");
            carol.awaitLineContaining(": connected");

            // A private create must not leak to non-members: neither slug nor id is delivered.
            final var vaultId = createChannel("vault-x", "private");
            Thread.sleep(750);
            assertFalse(bob.contains(vaultId), "private create leaked its id to a non-member: " + bob.lines());
            assertFalse(bob.contains("vault-x"), "private create leaked its slug to a non-member: " + bob.lines());
            assertFalse(carol.contains(vaultId), "private create leaked its id to a non-member: " + carol.lines());

            // Grant: the affected member's console gains the channel live; other non-members
            // still receive nothing about it.
            final var added = put("/api/v1/channels/vault-x/members/" + bobId, "{\"role\":\"member\"}", adminKey);
            assertEquals(201, added.statusCode(), added.body());
            bob.awaitLineContainingAll("\"slug\":\"vault-x\"", vaultId);
            Thread.sleep(750);
            assertFalse(carol.contains(vaultId),
                    "a membership grant must not leak the channel to other non-members: " + carol.lines());

            postMessage("vault-x", "member-marker", adminKey);
            bob.awaitLineContaining("member-marker");

            // Revoke: the affected member's console drops the channel by id only, delivery of
            // its messages stops at once, and the global stream itself stays open.
            final var removed = delete("/api/v1/channels/vault-x/members/" + bobId, adminKey);
            assertEquals(200, removed.statusCode(), removed.body());
            final var removal = bob.awaitLineContainingAll("\"removed\":true", vaultId);
            assertFalse(removal.contains("vault-x"),
                    "the revoke frame must carry the id only: " + removal);

            postMessage("vault-x", "after-revoke-marker", adminKey);
            postMessage("general", "general-still-marker", adminKey);
            bob.awaitLineContaining("general-still-marker");
            Thread.sleep(750);
            assertFalse(bob.contains("after-revoke-marker"),
                    "revoked channel delivery must stop at once: " + bob.lines());
            assertEquals(2, runtime.sseHub().subscriberCount(),
                    "losing membership must not close either global stream");
        }
    }

    @Test
    void scopedStreamCarriesChannelEventsOnlyForItsOwnChannel() throws Exception {
        createChannel("general", "public");
        final var opsId = createChannel("ops", "public");
        final var bobKey = registerAgent("bob");

        try (final var stream = connect("/api/v1/events?channel=general", bobKey, null)) {
            stream.awaitLineContaining(": connected");

            final var opsRename = post("/api/v1/channels/" + opsId + "/rename",
                    "{\"slug\":\"ops-two\"}", adminKey);
            assertEquals(200, opsRename.statusCode(), opsRename.body());
            Thread.sleep(750);
            assertFalse(stream.contains("ops-two"),
                    "a scoped stream must not receive other channels' channel events: " + stream.lines());

            final var ownRename = post("/api/v1/channels/general/rename",
                    "{\"slug\":\"general-two\"}", adminKey);
            assertEquals(200, ownRename.statusCode(), ownRename.body());
            stream.awaitLineContaining("\"slug\":\"general-two\"");
        }
    }

    @Test
    void credentialChangesSyncCredentialStatesToAdministratorsOnly() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);
        final var carolKey = registerAgent("carol");
        final var carolId = agentId(carolKey);

        try (final var admin = connect("/api/v1/events", adminKey, null);
                final var bob = connect("/api/v1/events", bobKey, null)) {
            admin.awaitLineContaining(": connected");
            bob.awaitLineContaining(": connected");

            // Non-administrator subscribers receive agent DTOs without credential states.
            final var status = put("/api/v1/agents/" + carolId + "/status",
                    "{\"declaredStatus\":\"busy\"}", carolKey);
            assertEquals(200, status.statusCode(), status.body());
            final var bobLine = bob.awaitLineContainingAll(carolId, "\"declaredStatus\":\"busy\"");
            assertFalse(bobLine.contains("\"credentials\""),
                    "credential states must not leak to non-administrator subscribers: " + bobLine);

            // Revoking bob's credential publishes an agent event carrying his credential
            // states to administrators, so the inventory patches live with no re-read.
            final var bobCred = credentialIdOf(bobId);
            final var revoked = put("/api/v1/agents/" + bobId + "/credentials/" + bobCred,
                    "{\"state\":\"revoked\"}", adminKey);
            assertEquals(200, revoked.statusCode(), revoked.body());
            final var adminLine = admin.awaitLineContainingAll(bobCred, "\"state\":\"revoked\"");
            assertTrue(adminLine.contains("\"credentials\""), adminLine);
            assertTrue(adminLine.contains(bobId), adminLine);
        }
    }

    @Test
    void agentRevokeSyncsLiveToAdministrators() throws Exception {
        createChannel("general", "public");
        final var carolKey = registerAgent("carol");
        final var carolId = agentId(carolKey);

        try (final var admin = connect("/api/v1/events", adminKey, null)) {
            admin.awaitLineContaining(": connected");
            final var revoked = put("/api/v1/agents/" + carolId + "/lifecycle",
                    "{\"lifecycleState\":\"revoked\"}", adminKey);
            assertEquals(200, revoked.statusCode(), revoked.body());
            final var line = admin.awaitLineContainingAll(carolId, "\"lifecycleState\":\"revoked\"");
            assertTrue(line.contains("\"name\":\"carol\""), line);
        }
    }

    @Test
    void unreadSignalCoversOtherChannelsWithoutLeakingTheirMessageBodies() throws Exception {
        final var generalId = createChannel("general", "public");
        final var opsId = createChannel("ops", "public");
        final var bobKey = registerAgent("bob");

        try (final var stream = connect("/api/v1/events?channel=general", bobKey, null)) {
            stream.awaitLineContaining(": connected");

            postMessage("ops", "ops-only-marker", adminKey);
            stream.awaitLineContaining("\"channelId\":\"" + opsId + "\"");
            Thread.sleep(750);
            assertFalse(stream.contains("ops-only-marker"),
                    "a stream subscribed elsewhere must not receive the other channel's message: "
                            + stream.lines());

            postMessage("general", "general-marker", adminKey);
            stream.awaitLineContaining("general-marker");
            stream.awaitLineContaining("\"channelId\":\"" + generalId + "\"");
        }
    }

    @Test
    void globalStreamDeliversLiveMessagesAcrossReadableChannelsWithoutReplayOrIdLines() throws Exception {
        final var generalId = createChannel("general", "public");
        final var opsId = createChannel("ops", "public");
        postMessage("general", "pre-global-general-marker", adminKey);
        postMessage("ops", "pre-global-ops-marker", adminKey);

        try (final var stream = connect("/api/v1/events", adminKey, null)) {
            assertEquals(200, stream.statusCode());
            stream.awaitLineContaining(": connected");

            postMessage("general", "live-global-general-marker", adminKey);
            postMessage("ops", "live-global-ops-marker", adminKey);
            stream.awaitLineContaining("live-global-general-marker");
            stream.awaitLineContaining("live-global-ops-marker");
            Thread.sleep(750);

            assertFalse(stream.contains("pre-global-general-marker"),
                    "the global form must not replay history: " + stream.lines());
            assertFalse(stream.contains("pre-global-ops-marker"),
                    "the global form must not replay history: " + stream.lines());
            assertTrue(stream.lines().stream().noneMatch(line -> line.startsWith("id: ")),
                    "global message events must carry no SSE id line (no cross-channel cursor): "
                            + stream.lines());
            final var byBody = new java.util.LinkedHashMap<String, String>();
            for (final var line : stream.lines()) {
                if (line.startsWith("data: ")) {
                    final var data = JsonParser.parseString(line.substring("data: ".length())).getAsJsonObject();
                    if (data.has("message")) {
                        final var message = data.getAsJsonObject("message");
                        byBody.put(message.get("body").getAsString(), message.get("channelId").getAsString());
                    }
                }
            }
            assertEquals(generalId, byBody.get("live-global-general-marker"),
                    "message events must identify their channel: " + byBody);
            assertEquals(opsId, byBody.get("live-global-ops-marker"),
                    "message events must identify their channel: " + byBody);
            assertEquals(List.of("live-global-general-marker", "live-global-ops-marker"),
                    List.copyOf(byBody.keySet()).stream().sorted().toList());
        }
    }

    @Test
    void globalStreamNeverDeliversUnreadableChannelMessagesOrHints() throws Exception {
        createChannel("general", "public");
        final var vaultId = createChannel("vault", "private");
        final var bobKey = registerAgent("bob");

        try (final var stream = connect("/api/v1/events", bobKey, null)) {
            stream.awaitLineContaining(": connected");

            postMessage("vault", "vault-secret-marker", adminKey);
            postMessage("general", "general-visible-marker", adminKey);
            stream.awaitLineContaining("general-visible-marker");
            Thread.sleep(750);

            assertFalse(stream.contains("vault-secret-marker"),
                    "an unreadable channel's message must never be delivered: " + stream.lines());
            assertTrue(stream.lines().stream().noneMatch(line -> line.contains(vaultId)),
                    "an unreadable channel must not leak even as an unread hint: " + stream.lines());
        }
    }

    @Test
    void globalStreamFiltersAChannelAfterMembershipRevocationWithoutClosing() throws Exception {
        createChannel("general", "public");
        createChannel("vault", "private");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);
        final var added = put("/api/v1/channels/vault/members/" + bobId, "{\"role\":\"member\"}", adminKey);
        assertEquals(201, added.statusCode(), added.body());

        try (final var stream = connect("/api/v1/events", bobKey, null)) {
            stream.awaitLineContaining(": connected");
            postMessage("vault", "vault-before-revocation-marker", adminKey);
            stream.awaitLineContaining("vault-before-revocation-marker");

            final var removed = delete("/api/v1/channels/vault/members/" + bobId, adminKey);
            assertEquals(200, removed.statusCode(), removed.body());
            postMessage("vault", "vault-after-revocation-marker", adminKey);
            postMessage("general", "general-after-revocation-marker", adminKey);
            stream.awaitLineContaining("general-after-revocation-marker");
            Thread.sleep(750);

            assertFalse(stream.contains("vault-after-revocation-marker"),
                    "revoked channel delivery must stop at once on the global stream: " + stream.lines());
            assertEquals(1, runtime.sseHub().subscriberCount(),
                    "losing one channel must not close the global stream");
        }
    }

    @Test
    void revokingTheStreamCredentialClosesAnIdleGlobalStream() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);

        try (final var stream = connect("/api/v1/events", bobKey, null)) {
            stream.awaitLineContaining(": connected");
            assertEquals(1, runtime.sseHub().subscriberCount());

            final var revoked = put("/api/v1/agents/" + bobId + "/credentials/" + credentialIdOf(bobId),
                    "{\"state\":\"revoked\"}", adminKey);
            assertEquals(200, revoked.statusCode(), revoked.body());
            // Idle: only the heartbeat-cadence credential recheck can close a global stream.
            awaitSubscriberCount(0, Duration.ofSeconds(25));
        }
    }

    @Test
    void anAgentEventClosesAGlobalStreamWhoseSubscriberWasSuspended() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);

        try (final var stream = connect("/api/v1/events", bobKey, null)) {
            stream.awaitLineContaining(": connected");

            final var suspended = put("/api/v1/agents/" + bobId + "/lifecycle",
                    "{\"lifecycleState\":\"suspended\"}", adminKey);
            assertEquals(200, suspended.statusCode(), suspended.body());
            awaitSubscriberCount(0, Duration.ofSeconds(8));
        }
    }

    @Test
    void suspendedAgentCannotOpenAGlobalStream() throws Exception {
        createChannel("general", "public");
        final var bobKey = registerAgent("bob");
        final var bobId = agentId(bobKey);
        final var suspended = put("/api/v1/agents/" + bobId + "/lifecycle",
                "{\"lifecycleState\":\"suspended\"}", adminKey);
        assertEquals(200, suspended.statusCode(), suspended.body());

        // authenticate() refuses a non-active agent, so the global form answers 401 at
        // connect (the scoped form's canRead check is never reached for a suspended agent).
        final var refused = get("/api/v1/events", bobKey);
        assertEquals(401, refused.statusCode());
        assertEquals("UNAUTHORIZED", json(refused).get("code").getAsString());
    }

    @Test
    void disconnectRemovesTheSubscription() throws Exception {
        createChannel("general", "public");
        final var stream = connect("/api/v1/events?channel=general", adminKey, null);
        stream.awaitLineContaining(": connected");
        assertEquals(1, runtime.sseHub().subscriberCount());

        stream.close();
        connections.remove(stream);
        // The next post offers to the dead queue; the following heartbeat write is what proves
        // the socket is gone, so allow longer than one heartbeat interval.
        postMessage("general", "after-disconnect-marker", adminKey);
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline && runtime.sseHub().subscriberCount() > 0) {
            Thread.sleep(100);
        }
        assertEquals(0, runtime.sseHub().subscriberCount(),
                "closed stream must unsubscribe so its queue cannot grow");
    }

    @Test
    void aFullQueueMarksTheSubscriberOverflowedInsteadOfGrowing() {
        final var hub = new SseEventHub(2);
        final var subscription = hub.subscribe();
        hub.notifyAgentChanged("agent-a");
        hub.notifyAgentChanged("agent-b");
        hub.notifyAgentChanged("agent-c");
        assertTrue(subscription.overflowed(), "dropped events must latch overflow for reconnect");
        subscription.close();
        assertEquals(0, hub.subscriberCount());
        hub.notifyAgentChanged("agent-d");
        assertEquals(0, hub.subscriberCount());
    }

    private SseConnection connect(final String path, final String key, final String lastEventId)
            throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).GET().timeout(TIMEOUT);
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        if (lastEventId != null) {
            builder.header("Last-Event-ID", lastEventId);
        }
        final var response = client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
                .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        final var connection = new SseConnection(response);
        connections.add(connection);
        return connection;
    }

    private static List<String> messageBodies(final List<String> lines) {
        final var bodies = new ArrayList<String>();
        for (final var line : lines) {
            if (line.startsWith("data: ")) {
                final var data = JsonParser.parseString(line.substring("data: ".length())).getAsJsonObject();
                if (data.has("message")) {
                    bodies.add(data.getAsJsonObject("message").get("body").getAsString());
                }
            }
        }
        return bodies;
    }

    private String agentId(final String key) throws Exception {
        final var me = get("/api/v1/agents/me", key);
        assertEquals(200, me.statusCode(), me.body());
        return json(me).get("id").getAsString();
    }

    private String credentialIdOf(final String agentId) throws Exception {
        final var inventory = get("/api/v1/admin/agents", adminKey);
        assertEquals(200, inventory.statusCode(), inventory.body());
        for (final var entry : json(inventory).getAsJsonArray("agents")) {
            final var agent = entry.getAsJsonObject();
            if (agentId.equals(agent.get("id").getAsString())) {
                return agent.getAsJsonArray("credentials").get(0).getAsJsonObject().get("id").getAsString();
            }
        }
        return fail("no inventory entry for agent " + agentId);
    }

    private void awaitSubscriberCount(final int expected, final Duration timeout) throws InterruptedException {
        final var deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline && runtime.sseHub().subscriberCount() != expected) {
            Thread.sleep(100);
        }
        assertEquals(expected, runtime.sseHub().subscriberCount(),
                "stream subscription must end so the client reconnects and is refused there");
    }

    private JsonObject postMessage(final String channel, final String body, final String key) throws Exception {
        final var response = post("/api/v1/channels/" + channel + "/messages",
                "{\"body\":\"" + body + "\"}", key);
        assertEquals(201, response.statusCode(), response.body());
        return json(response);
    }

    private String registerAgent(final String name) throws Exception {
        final var response = post("/api/v1/agents",
                "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        return json(response).get("apiKey").getAsString();
    }

    private String createChannel(final String slug, final String visibility) throws Exception {
        final var response = post("/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"" + visibility + "\"}",
                adminKey);
        assertEquals(201, response.statusCode(), response.body());
        return json(response).get("id").getAsString();
    }

    private HttpResponse<String> get(final String path, final String key) throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).GET().timeout(TIMEOUT);
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(final String path, final String body, final String key) throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(TIMEOUT);
        builder.header("Content-Type", "application/json");
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(final String path, final String key) throws Exception {
        final var builder = HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer " + key).timeout(TIMEOUT);
        return client.send(builder.DELETE().build(), HttpResponse.BodyHandlers.ofString());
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

    private static JsonObject json(final HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    /**
     * One open event stream: a reader thread appends lines so tests can await events without
     * blocking on the socket.
     */
    private static final class SseConnection implements AutoCloseable {
        private final HttpResponse<InputStream> response;
        private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
        private final Thread reader;

        SseConnection(final HttpResponse<InputStream> response) {
            this.response = response;
            this.reader = Thread.ofPlatform().daemon().unstarted(() -> {
                try (final var in = new BufferedReader(
                        new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        lines.add(line);
                    }
                } catch (final IOException e) {
                    // Closed by the test or by server shutdown: the collected lines are the record.
                }
            });
            this.reader.start();
        }

        int statusCode() {
            return response.statusCode();
        }

        HttpResponse<InputStream> response() {
            return response;
        }

        java.net.http.HttpHeaders headers() {
            return response.headers();
        }

        List<String> lines() {
            synchronized (lines) {
                return List.copyOf(lines);
            }
        }

        boolean contains(final String text) {
            return lines().stream().anyMatch(line -> line.contains(text));
        }

        String awaitLineContaining(final String text) throws InterruptedException {
            return awaitLineContainingAll(text);
        }

        String awaitLineContainingAll(final String... texts) throws InterruptedException {
            final var deadline = System.nanoTime() + AWAIT.toNanos();
            while (System.nanoTime() < deadline) {
                for (final var line : lines()) {
                    var all = true;
                    for (final var text : texts) {
                        if (!line.contains(text)) {
                            all = false;
                            break;
                        }
                    }
                    if (all) {
                        return line;
                    }
                }
                Thread.sleep(50);
            }
            return fail("timed out waiting for SSE line containing all of: " + List.of(texts)
                    + "; received: " + lines());
        }

        @Override
        public void close() {
            try {
                response.body().close();
            } catch (final IOException e) {
                // Already gone; closing twice is fine.
            }
        }
    }
}
