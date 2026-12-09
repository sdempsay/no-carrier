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
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Renaming a channel's slug: administrator only, audited, and followed by every route that takes a slug. The old
 * slug stays reserved and resolves to the channel, cursors, thread archive state, and wake lists are unchanged, and
 * it all survives a restart.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelRenameApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String SECRET = "sk-live-SECRET-4242";

    @TempDir
    private Path dataDir;

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
    private String adminId;
    private HttpServer stub;
    private final List<String> wakeBodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        start();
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
    void aRenamedChannelAnswersToItsNewSlugItsIdAndItsOldSlugOnEveryRoute() {
        final var bob = register("bob");
        final var alice = register("alice");
        grant(alice.id(), "[\"archive\"]");
        final var channelId = createChannel("ops", "public");
        final var first = id(post("/api/v1/channels/ops/messages", "{\"body\":\"first\"}", adminKey));
        final var thread = id(post("/api/v1/channels/ops/messages", "{\"body\":\"old thread\"}", adminKey));
        assertEquals(200, post("/api/v1/agents/me/mark_read", "{\"channel\":\"ops\"}", bob.key()).statusCode());
        assertEquals(0, body(get("/api/v1/agents/me/unread", bob.key())).get("totalUnread").getAsInt());
        assertEquals(200, post("/api/v1/channels/ops/threads/archive",
                "{\"threadIds\":[\"" + thread + "\"],\"inactiveDays\":0}", alice.key()).statusCode());

        final var renamed = post("/api/v1/channels/ops/rename", "{\"slug\":\"operations\",\"name\":\"Operations\"}",
                adminKey);
        assertEquals(200, renamed.statusCode(), renamed.body());
        final var view = body(renamed);
        assertEquals("operations", view.getAsJsonObject("channel").get("slug").getAsString());
        assertEquals("Operations", view.getAsJsonObject("channel").get("name").getAsString());
        assertEquals(channelId, view.getAsJsonObject("channel").get("id").getAsString());
        assertEquals("ops", view.get("previousSlug").getAsString());
        assertEquals("ops", view.getAsJsonArray("aliases").get(0).getAsString());

        for (final var address : List.of("operations", "ops", channelId)) {
            final var channel = body(get("/api/v1/channels/" + address, bob.key()));
            assertEquals(channelId, channel.get("id").getAsString(), address);
            assertEquals("operations", channel.get("slug").getAsString(), address);
            final var messages = array(get("/api/v1/channels/" + address + "/messages", bob.key()));
            assertEquals(1, messages.size(), address + ": the archived thread stays archived");
            assertEquals(first, messages.get(0).getAsJsonObject().get("id").getAsString());
            final var withArchived = array(get("/api/v1/channels/" + address + "/messages?includeArchived=true",
                    bob.key()));
            assertEquals(2, withArchived.size(), address);
        }
        assertEquals(List.of("operations"), slugs(array(get("/api/v1/channels", bob.key()))));

        final var posted = post("/api/v1/channels/ops/messages", "{\"body\":\"via old slug\"}", bob.key());
        assertEquals(201, posted.statusCode(), posted.body());
        assertEquals(channelId, body(posted).get("channelId").getAsString());
        final var unread = body(get("/api/v1/agents/me/unread", alice.key()));
        assertTrue(unread.toString().contains("via old slug"), unread.toString());
        final var bobUnread = body(get("/api/v1/agents/me/unread", bob.key())).toString();
        assertFalse(bobUnread.contains(first) || bobUnread.contains(thread),
                "the cursor was keyed by id and did not move: " + bobUnread);
        assertEquals(200, post("/api/v1/agents/me/mark_read", "{\"channel\":\"ops\"}", bob.key()).statusCode());
        assertEquals(200, get("/api/v1/channels/ops/threads/stale?inactiveDays=0", alice.key()).statusCode());
        assertEquals(200, put("/api/v1/channels/ops", "{\"name\":\"Ops again\"}", adminKey).statusCode());
        assertEquals("Ops again", body(get("/api/v1/channels/operations", bob.key())).get("name").getAsString());
        assertEquals(404, get("/api/v1/channels/never-used", bob.key()).statusCode());
    }

    @Test
    void anOldSlugStaysReservedAndEveryRefusalChangesNothing() {
        final var bob = register("bob");
        createChannel("ops", "public");
        createChannel("taken", "public");
        final var archived = createChannel("shelved", "public");
        final var deleted = createChannel("binned", "public");
        assertEquals(200, post("/api/v1/channels/" + archived + "/archive", "", adminKey).statusCode());
        assertEquals(200, send("DELETE", "/api/v1/channels/" + deleted, null, adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/ops/rename", "{\"slug\":\"operations\"}", adminKey).statusCode());

        assertEquals(401, post("/api/v1/channels/operations/rename", "{\"slug\":\"x\"}", "nope").statusCode());
        final var denied = post("/api/v1/channels/operations/rename", "{\"slug\":\"x\"}", bob.key());
        assertEquals(403, denied.statusCode(), denied.body());
        assertEquals(403, get("/api/v1/channels/operations/aliases", bob.key()).statusCode());
        assertEquals(404, post("/api/v1/channels/missing/rename", "{\"slug\":\"x\"}", adminKey).statusCode());

        assertEquals(422, post("/api/v1/channels/operations/rename", "{}", adminKey).statusCode());
        assertEquals(422, post("/api/v1/channels/operations/rename", "", adminKey).statusCode());
        assertEquals(422, post("/api/v1/channels/operations/rename", "{\"slug\":\" \"}", adminKey).statusCode());
        assertEquals(422, post("/api/v1/channels/operations/rename", "{\"slug\":\"Bad_Slug\"}", adminKey)
                .statusCode());
        assertEquals(422, post("/api/v1/channels/operations/rename",
                "{\"slug\":\"fine\",\"name\":\"" + "n".repeat(101) + "\"}", adminKey).statusCode());

        for (final var slug : List.of("operations", "ops", "taken", "shelved", "binned")) {
            final var refused = post("/api/v1/channels/operations/rename", "{\"slug\":\"" + slug + "\"}", adminKey);
            assertEquals(409, refused.statusCode(), slug + ": " + refused.body());
            assertEquals("CONFLICT", body(refused).get("code").getAsString());
        }
        assertEquals(409, post("/api/v1/channels/taken/rename", "{\"slug\":\"ops\"}", adminKey).statusCode(),
                "another channel cannot take an old slug");
        assertEquals(409, post("/api/v1/channels", "{\"slug\":\"ops\",\"name\":\"Squatter\"}", adminKey)
                .statusCode(), "a new channel cannot take an old slug");
        assertEquals(409, post("/api/v1/channels", "{\"slug\":\"operations\",\"name\":\"Squatter\"}", adminKey)
                .statusCode());

        assertEquals("operations", body(get("/api/v1/channels/operations", adminKey)).get("slug").getAsString());
        assertEquals("taken", body(get("/api/v1/channels/taken", adminKey)).get("slug").getAsString());
        assertEquals(1, auditActions().stream().filter("channel.rename"::equals).count(),
                "only the one successful rename is audited");
    }

    @Test
    void aliasesListEveryOldSlugOldestFirstAndResolveThroughAnyOfThem() {
        final var bob = register("bob");
        final var channelId = createChannel("ops", "private");
        assertEquals(200, post("/api/v1/channels/ops/rename", "{\"slug\":\"operations\"}", adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/ops/rename", "{\"slug\":\"operations-2\"}", adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/" + channelId + "/rename", "{\"slug\":\"operations-3\"}", adminKey)
                .statusCode());

        for (final var address : List.of("ops", "operations", "operations-2", "operations-3", channelId)) {
            final var listed = body(get("/api/v1/channels/" + address + "/aliases", adminKey));
            assertEquals(channelId, listed.get("channelId").getAsString(), address);
            assertEquals("operations-3", listed.get("slug").getAsString(), address);
            assertEquals("[\"ops\",\"operations\",\"operations-2\"]", listed.getAsJsonArray("aliases").toString());
        }
        assertEquals(404, get("/api/v1/channels/missing/aliases", adminKey).statusCode());
        assertEquals(403, get("/api/v1/channels/ops", bob.key()).statusCode(),
                "an old slug does not widen access to a private channel");
        assertEquals(200, get("/api/v1/channels/ops/messages", adminKey).statusCode());
    }

    @Test
    void wakeListsKeepWorkingAndShowTheNewSlug() {
        final var peyton = register("peyton");
        createChannel("peyton", "public");
        createChannel("ops", "public");
        assertEquals(200, put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":1}", adminKey).statusCode());
        assertEquals(200, put("/api/v1/agents/" + peyton.id() + "/wake", "{\"wakeUrl\":\"http://127.0.0.1:"
                + stub.getAddress().getPort() + "/wake\",\"wakeKey\":\"wk\",\"wakeChannelSlugs\":\"ops\"}",
                adminKey).statusCode());

        assertEquals(200, post("/api/v1/channels/ops/rename", "{\"slug\":\"operations\"}", adminKey).statusCode());
        assertEquals("operations", body(get("/api/v1/agents/" + peyton.id() + "/wake", adminKey))
                .get("wakeChannelSlugs").getAsString(), "the stored list follows the rename");

        post("/api/v1/channels/operations/messages", "{\"body\":\"after rename\"}", adminKey);
        pause(1_800);
        assertEquals(1, wakeBodies.size(), "the wake entry still matches the renamed channel");
        assertTrue(wakeBodies.get(0).contains("operations"), wakeBodies.get(0));

        wakeBodies.clear();
        post("/api/v1/channels/ops/messages", "{\"body\":\"via old slug\"}", adminKey);
        pause(1_800);
        assertEquals(1, wakeBodies.size());

        assertEquals(200, put("/api/v1/agents/" + peyton.id() + "/wake",
                "{\"wakeUrl\":\"http://127.0.0.1:" + stub.getAddress().getPort()
                + "/wake\",\"wakeChannelSlugs\":\"ops\"}", adminKey).statusCode(),
                "an administrator may give the old slug");
        assertEquals("operations", body(get("/api/v1/agents/" + peyton.id() + "/wake", adminKey))
                .get("wakeChannelSlugs").getAsString(), "and it is stored under the current slug");
    }

    @Test
    void everyRenameIsAuditedWithOldAndNewSlugAndNoSecrets() {
        final var channelId = createChannel("ops", "public");
        post("/api/v1/channels/ops/messages", "{\"body\":\"" + SECRET + "\"}", adminKey);

        assertEquals(200, post("/api/v1/channels/ops/rename", "{\"slug\":\"operations\"}", adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/" + channelId + "/rename",
                "{\"slug\":\"operations-2\",\"name\":\"Operations Two\"}", adminKey).statusCode());

        final var entries = audit();
        final var latest = entries.get(0).getAsJsonObject();
        assertEquals("channel.update", latest.get("action").getAsString(), "a changed name is its own row");
        assertEquals(channelId, latest.get("targetId").getAsString());
        final var second = entries.get(1).getAsJsonObject();
        assertEquals("channel.rename", second.get("action").getAsString());
        assertEquals("channel.rename", second.get("targetType").getAsString());
        assertEquals(channelId + ":operations:operations-2", second.get("targetId").getAsString());
        assertEquals(adminId, second.get("actorAgentId").getAsString());
        assertNotNull(second.get("at"));
        final var first = entries.get(2).getAsJsonObject();
        assertEquals("channel.rename", first.get("action").getAsString());
        assertEquals(channelId + ":ops:operations", first.get("targetId").getAsString());
        assertFalse(audit().toString().contains(SECRET));
        assertEquals(1, auditActions().stream().filter("channel.update"::equals).count(),
                "a rename that keeps the name adds no update row");
    }

    @Test
    void aRenameAndItsAliasesSurviveARestart() {
        final var channelId = createChannel("ops", "public");
        post("/api/v1/channels/ops/messages", "{\"body\":\"kept\"}", adminKey);
        assertEquals(200, post("/api/v1/channels/ops/rename", "{\"slug\":\"operations\"}", adminKey).statusCode());

        runtime.close();
        start();

        final var channel = body(get("/api/v1/channels/ops", adminKey));
        assertEquals(channelId, channel.get("id").getAsString());
        assertEquals("operations", channel.get("slug").getAsString());
        assertEquals(1, array(get("/api/v1/channels/ops/messages", adminKey)).size());
        assertEquals("[\"ops\"]", body(get("/api/v1/channels/operations/aliases", adminKey)).getAsJsonArray("aliases")
                .toString());
        assertEquals(409, post("/api/v1/channels", "{\"slug\":\"ops\",\"name\":\"Squatter\"}", adminKey).statusCode());
        createChannel("other", "public");
        assertEquals(409, post("/api/v1/channels/other/rename", "{\"slug\":\"ops\"}", adminKey).statusCode());
    }

    private void start() {
        final var started = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.onDisk(dataDir, 0))).execute();
        assertTrue(started.wasNoError());
        runtime = started.response();
        base = "http://127.0.0.1:" + runtime.port();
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

    private void grant(final String agentId, final String capabilities) {
        final var response = put("/api/v1/agents/" + agentId + "/capabilities",
                "{\"capabilities\":" + capabilities + "}", adminKey);
        assertEquals(200, response.statusCode(), response.body());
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
