package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.UUID;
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
 * Private-channel members: managed by an administrator or the channel's owner, audited, and followed at once by
 * reads, posts, long-polls, and wakes.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelMemberApiTest {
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
    void aMemberReadsAndPostsInItsPrivateChannelAndANonMemberCannot() {
        final var alice = register("alice");
        final var bob = register("bob");
        createChannel("vault", "private");
        final var rootId = id(post("/api/v1/channels/vault/messages", "{\"body\":\"history\"}", adminKey));
        assertEquals(403, get("/api/v1/channels/vault/messages", alice.key()).statusCode(), "not yet a member");

        final var added = put("/api/v1/channels/vault/members/" + alice.id(), "{\"role\":\"member\"}", adminKey);
        assertEquals(201, added.statusCode(), added.body());
        assertEquals("member", body(added).getAsJsonObject("member").get("role").getAsString());
        assertTrue(body(added).getAsJsonObject("member").get("active").getAsBoolean());

        assertEquals(200, get("/api/v1/channels/vault", alice.key()).statusCode());
        assertEquals(rootId, array(get("/api/v1/channels/vault/messages", alice.key())).get(0).getAsJsonObject()
                .get("id").getAsString());
        assertEquals(201, post("/api/v1/channels/vault/messages", "{\"body\":\"hello\"}", alice.key()).statusCode());
        assertTrue(get("/api/v1/agents/me/unread", alice.key()).body().contains("vault"));
        assertEquals(200, post("/api/v1/agents/me/mark_read", "{\"channel\":\"vault\"}", alice.key()).statusCode());

        assertEquals(403, get("/api/v1/channels/vault/messages", bob.key()).statusCode());
        assertEquals(403, post("/api/v1/channels/vault/messages", "{\"body\":\"hi\"}", bob.key()).statusCode());
        assertEquals(403, get("/api/v1/channels/vault", bob.key()).statusCode());
    }

    @Test
    void channelListShowsAccessiblePrivateChannelsToAdministratorsAndMembersOnly() {
        final var alice = register("alice");
        final var bob = register("bob");
        createChannel("general", "public");
        createChannel("vault", "private");
        createChannel("annex", "private");
        assertEquals(201, put("/api/v1/channels/vault/members/" + alice.id(), "{\"role\":\"member\"}", adminKey)
                .statusCode());

        assertEquals(List.of("general"), slugs(array(get("/api/v1/channels", bob.key()))),
                "a non-member non-administrator sees public channels only");
        final var memberSlugs = slugs(array(get("/api/v1/channels", alice.key())));
        assertTrue(memberSlugs.contains("general") && memberSlugs.contains("vault"),
                "a member sees their private channel");
        assertFalse(memberSlugs.contains("annex"), "membership is per channel");
        final var adminSlugs = slugs(array(get("/api/v1/channels", adminKey)));
        assertTrue(adminSlugs.containsAll(List.of("general", "vault", "annex")),
                "an administrator sees private channels too");

        assertEquals(200, delete("/api/v1/channels/vault/members/" + alice.id(), adminKey).statusCode());
        assertFalse(slugs(array(get("/api/v1/channels", alice.key()))).contains("vault"),
                "removal drops the private channel from the next list");

        createChannel("oldvault", "private");
        assertEquals(200, post("/api/v1/channels/oldvault/archive", "", adminKey).statusCode());
        assertFalse(slugs(array(get("/api/v1/channels", adminKey))).contains("oldvault"),
                "an archived private channel stays out of the default list");
        assertTrue(slugs(array(get("/api/v1/channels?includeArchived=true", adminKey))).contains("oldvault"),
                "an administrator listing archived channels still sees it");
        assertEquals(403, get("/api/v1/channels?includeArchived=true", alice.key()).statusCode());
    }

    @Test
    void removalTakesAwayReadPostUnreadAndAParkedLongPollOnTheNextRequest() {
        final var alice = register("alice");
        createChannel("vault", "private");
        assertEquals(201, put("/api/v1/channels/vault/members/" + alice.id(), "{\"role\":\"member\"}", adminKey)
                .statusCode());
        final var rootId = id(post("/api/v1/channels/vault/messages", "{\"body\":\"first\"}", adminKey));
        assertTrue(get("/api/v1/agents/me/unread", alice.key()).body().contains(rootId));
        final var parked = CompletableFuture.supplyAsync(() ->
                get("/api/v1/channels/vault/messages?wait=30&after=" + rootId, alice.key()));
        pause(500);
        assertFalse(parked.isDone(), "the long-poll is held open");

        final var started = System.nanoTime();
        final var removed = delete("/api/v1/channels/vault/members/" + alice.id(), adminKey);
        assertEquals(200, removed.statusCode(), removed.body());
        assertFalse(body(removed).getAsJsonObject("member").get("active").getAsBoolean());
        assertEquals("member", body(removed).get("previousRole").getAsString());

        final var released = parked.orTimeout(10, TimeUnit.SECONDS).join();
        assertEquals(403, released.statusCode(), released.body());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 10,
                "the parked long-poll did not wait for its timeout");
        assertEquals(403, get("/api/v1/channels/vault/messages", alice.key()).statusCode());
        assertEquals(403, get("/api/v1/channels/vault", alice.key()).statusCode());
        assertEquals(403, post("/api/v1/channels/vault/messages", "{\"body\":\"hi\"}", alice.key()).statusCode());
        assertFalse(get("/api/v1/agents/me/unread", alice.key()).body().contains(rootId));
        assertEquals(404, delete("/api/v1/channels/vault/members/" + alice.id(), adminKey).statusCode(),
                "already removed");
    }

    @Test
    void reAddingWritesANewRecordAndTheRevokedOneStaysInHistory() {
        final var alice = register("alice");
        createChannel("vault", "private");
        final var first = body(put("/api/v1/channels/vault/members/" + alice.id(), "{\"role\":\"member\"}", adminKey))
                .getAsJsonObject("member").get("id").getAsString();
        assertEquals(200, delete("/api/v1/channels/vault/members/" + alice.id(), adminKey).statusCode());
        final var second = put("/api/v1/channels/vault/members/" + alice.id(), "{\"role\":\"moderator\"}", adminKey);
        assertEquals(201, second.statusCode(), second.body());
        assertNotEquals(first, body(second).getAsJsonObject("member").get("id").getAsString());

        final var active = members("/api/v1/channels/vault/members", adminKey);
        assertEquals(1, active.size());
        assertEquals("moderator", active.get(0).getAsJsonObject().get("role").getAsString());
        final var history = members("/api/v1/channels/vault/members?includeRevoked=true", adminKey);
        assertEquals(2, history.size());
        assertEquals(first, history.get(0).getAsJsonObject().get("id").getAsString());
        assertFalse(history.get(0).getAsJsonObject().get("active").getAsBoolean());
        assertEquals(adminId, history.get(0).getAsJsonObject().get("revokedByAgentId").getAsString());
        assertEquals(422, get("/api/v1/channels/vault/members?includeRevoked=maybe", adminKey).statusCode());
    }

    @Test
    void anOwnerManagesMembersButMembersAndOutsidersCannotAndOwnerLeaveNeedsAnAdministrator() {
        final var owner = register("olive");
        final var member = register("mike");
        final var outsider = register("otto");
        final var other = register("opal");
        createChannel("vault", "private");
        createChannel("annex", "private");
        assertEquals(201, put("/api/v1/channels/vault/members/" + owner.id(), "{\"role\":\"owner\"}", adminKey)
                .statusCode());
        assertEquals(201, put("/api/v1/channels/vault/members/" + member.id(), "{\"role\":\"moderator\"}", adminKey)
                .statusCode());

        assertEquals(201, put("/api/v1/channels/vault/members/" + other.id(), "{\"role\":\"member\"}", owner.key())
                .statusCode(), "an owner adds members");
        assertEquals(200, put("/api/v1/channels/vault/members/" + other.id(), "{\"role\":\"moderator\"}", owner.key())
                .statusCode(), "an owner changes a role");
        assertEquals(3, members("/api/v1/channels/vault/members", owner.key()).size(), "an owner lists members");
        assertEquals(403, put("/api/v1/channels/annex/members/" + other.id(), "{\"role\":\"member\"}", owner.key())
                .statusCode(), "ownership is per channel");
        assertEquals(403, get("/api/v1/channels/annex/members", owner.key()).statusCode());

        for (final var denied : List.of(member, outsider)) {
            assertEquals(403, get("/api/v1/channels/vault/members", denied.key()).statusCode());
            assertEquals(403, put("/api/v1/channels/vault/members/" + denied.id(), "{\"role\":\"owner\"}",
                    denied.key()).statusCode());
            assertEquals(403, delete("/api/v1/channels/vault/members/" + owner.id(), denied.key()).statusCode());
        }
        assertEquals(401, get("/api/v1/channels/vault/members", "nope").statusCode());

        assertEquals(200, delete("/api/v1/channels/vault/members/" + owner.id(), owner.key()).statusCode(),
                "an owner may leave");
        assertEquals(403, get("/api/v1/channels/vault/members", owner.key()).statusCode());
        assertEquals(403, put("/api/v1/channels/vault/members/" + owner.id(), "{\"role\":\"owner\"}", owner.key())
                .statusCode(), "the former owner cannot take it back");
        assertEquals(403, put("/api/v1/channels/vault/members/" + member.id(), "{\"role\":\"owner\"}", member.key())
                .statusCode(), "nor can another member");
        assertEquals(201, put("/api/v1/channels/vault/members/" + owner.id(), "{\"role\":\"owner\"}", adminKey)
                .statusCode(), "an administrator recovers the channel");
        assertEquals(200, get("/api/v1/channels/vault/members", owner.key()).statusCode());
    }

    @Test
    void badRequestsAreRefusedAndChangeNothing() {
        final var alice = register("alice");
        createChannel("vault", "private");
        final var path = "/api/v1/channels/vault/members/" + alice.id();
        assertEquals(422, put(path, "{\"role\":\"boss\"}", adminKey).statusCode());
        assertEquals(422, put(path, "{}", adminKey).statusCode());
        assertEquals(422, put(path, "", adminKey).statusCode());
        assertEquals(404, put("/api/v1/channels/vault/members/" + UUID.randomUUID(),
                "{\"role\":\"member\"}", adminKey).statusCode());
        assertEquals(404, put("/api/v1/channels/vault/members/not-an-id", "{\"role\":\"member\"}", adminKey)
                .statusCode());
        assertEquals(404, put("/api/v1/channels/missing/members/" + alice.id(), "{\"role\":\"member\"}", adminKey)
                .statusCode());
        assertEquals(404, get("/api/v1/channels/missing/members", adminKey).statusCode());
        assertEquals(404, delete(path, adminKey).statusCode(), "never a member");
        assertEquals(0, members("/api/v1/channels/vault/members?includeRevoked=true", adminKey).size());
        assertTrue(auditActions().stream().noneMatch((final var action) -> action.startsWith("channel.member")),
                "refusals are not audited");
    }

    @Test
    void aPrivateChannelWakesOnlyMembersAndAdministratorsWithWakeConfigured() {
        final var member = register("mia");
        final var outsider = register("otto");
        final var removed = register("rex");
        final var poster = register("pat");
        createChannel("vault", "private");
        assertEquals(200, put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":1}", adminKey).statusCode());
        for (final var agent : List.of(member, outsider, removed)) {
            assertEquals(200, put("/api/v1/agents/" + agent.id() + "/wake", "{\"wakeUrl\":\"http://127.0.0.1:"
                    + stub.getAddress().getPort() + "/wake\",\"wakeKey\":\"wk\",\"wakeChannelSlugs\":\"vault\"}",
                    adminKey).statusCode());
        }
        assertEquals(201, put("/api/v1/channels/vault/members/" + poster.id(), "{\"role\":\"member\"}", adminKey)
                .statusCode());
        assertEquals(201, put("/api/v1/channels/vault/members/" + member.id(), "{\"role\":\"member\"}", adminKey)
                .statusCode());
        assertEquals(201, put("/api/v1/channels/vault/members/" + removed.id(), "{\"role\":\"member\"}", adminKey)
                .statusCode());

        post("/api/v1/channels/vault/messages", "{\"body\":\"one\"}", poster.key());
        assertEquals(2, awaitCount(2, 4_000), "the member and the member about to be removed are pinged");
        wakeBodies.clear();

        post("/api/v1/channels/vault/messages", "{\"body\":\"two\"}", poster.key());
        assertEquals(200, delete("/api/v1/channels/vault/members/" + removed.id(), adminKey).statusCode(),
                "removed while that wake is still pending");
        assertEquals(1, awaitCount(1, 4_000), "the pending wake for the removed member is dropped");
        pause(1_500);
        assertEquals(1, wakeBodies.size(), "only the remaining member is woken");
        wakeBodies.clear();

        post("/api/v1/channels/vault/messages", "{\"body\":\"three\"}", poster.key());
        pause(2_500);
        assertEquals(1, wakeBodies.size(), "a removed member is not woken by later posts");
    }

    @Test
    void everyAddRoleChangeAndRemovalIsAuditedWithIdsAndRolesOnly() {
        final var alice = register("alice");
        createChannel("vault", "private");
        final var channelId = body(get("/api/v1/channels/vault", adminKey)).get("id").getAsString();
        post("/api/v1/channels/vault/messages", "{\"body\":\"" + SECRET + "\"}", adminKey);
        final var path = "/api/v1/channels/vault/members/" + alice.id();

        assertEquals(201, put(path, "{\"role\":\"member\"}", adminKey).statusCode());
        assertEquals(200, put(path, "{\"role\":\"member\"}", adminKey).statusCode(), "no change, no audit row");
        assertEquals(200, put(path, "{\"role\":\"owner\"}", adminKey).statusCode());
        assertEquals(200, delete(path, alice.key()).statusCode(), "an owner removing itself is audited as itself");
        assertEquals(404, delete(path, adminKey).statusCode());

        final var entries = audit();
        final var memberRows = new ArrayList<JsonObject>();
        entries.forEach((final var entry) -> {
            if (entry.getAsJsonObject().get("action").getAsString().startsWith("channel.member")) {
                memberRows.add(entry.getAsJsonObject());
            }
        });
        assertEquals(3, memberRows.size());
        final var target = channelId + ":" + alice.id();
        final var remove = memberRows.get(0);
        final var role = memberRows.get(1);
        final var add = memberRows.get(2);
        assertEquals("channel.member.add.member", add.get("action").getAsString());
        assertEquals("channel.member.role.member.owner", role.get("action").getAsString());
        assertEquals("channel.member.remove.owner", remove.get("action").getAsString());
        assertEquals(alice.id(), remove.get("actorAgentId").getAsString());
        for (final var row : List.of(add, role)) {
            assertEquals(adminId, row.get("actorAgentId").getAsString());
        }
        for (final var row : memberRows) {
            assertEquals("channel.member", row.get("targetType").getAsString());
            assertEquals(target, row.get("targetId").getAsString());
            assertFalse(row.has("detail"));
        }
        assertFalse(entries.toString().contains(SECRET));
    }

    private int awaitCount(final int expected, final long millis) {
        final var deadline = System.nanoTime() + Duration.ofMillis(millis).toNanos();
        while (wakeBodies.size() < expected && System.nanoTime() < deadline) {
            pause(50);
        }
        return wakeBodies.size();
    }

    private static List<String> slugs(final JsonArray channels) {
        final var slugs = new ArrayList<String>();
        channels.forEach((final var channel) -> slugs.add(channel.getAsJsonObject().get("slug").getAsString()));
        return slugs;
    }

    private JsonArray members(final String path, final String key) {
        final var response = get(path, key);
        assertEquals(200, response.statusCode(), response.body());
        return body(response).getAsJsonArray("members");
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

    private String createChannel(final String slug, final String visibility) {
        return id(post("/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"" + visibility + "\"}",
                adminKey));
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

    private HttpResponse<String> delete(final String path, final String key) {
        return send("DELETE", path, null, key);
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
