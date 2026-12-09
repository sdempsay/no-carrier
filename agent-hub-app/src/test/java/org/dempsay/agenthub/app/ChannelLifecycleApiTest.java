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

/**
 * Channel archive, unarchive, soft delete, and restore: administrator only, undoable, audited, never freeing a slug,
 * and stopping posts and wakes while a channel is archived or deleted.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelLifecycleApiTest {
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
    void anArchivedChannelIsReadOnlyHiddenFromDefaultListsAndKeepsItsMessagesAndSlug() {
        final var bob = register("bob");
        final var channelId = createChannel("general", "public");
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"first\"}", bob.key()));

        final var archived = post("/api/v1/channels/general/archive", "", adminKey);
        assertEquals(200, archived.statusCode(), archived.body());
        final var view = body(archived);
        assertTrue(view.get("archived").getAsBoolean());
        assertEquals(adminId, view.get("archivedByAgentId").getAsString());
        assertNotNull(view.get("archivedAt"));
        assertFalse(view.get("deleted").getAsBoolean());

        assertFalse(slugs(array(get("/api/v1/channels", bob.key()))).contains("general"),
                "hidden from the default list");
        assertFalse(slugs(array(get("/api/v1/channels", adminKey))).contains("general"));
        assertTrue(slugs(array(get("/api/v1/channels?includeArchived=true", adminKey))).contains("general"));
        assertEquals(403, get("/api/v1/channels?includeArchived=true", bob.key()).statusCode(),
                "only an administrator lists archived channels");

        final var read = get("/api/v1/channels/general/messages", bob.key());
        assertEquals(200, read.statusCode(), "an archived channel can still be read");
        assertEquals(rootId, array(read).get(0).getAsJsonObject().get("id").getAsString());
        assertTrue(body(get("/api/v1/channels/general", bob.key())).get("archived").getAsBoolean());

        final var post = post("/api/v1/channels/general/messages", "{\"body\":\"more\"}", bob.key());
        assertEquals(409, post.statusCode());
        assertEquals("CHANNEL_ARCHIVED", body(post).get("code").getAsString());
        final var reply = post("/api/v1/channels/" + channelId + "/messages",
                "{\"body\":\"more\",\"parentMessageId\":\"" + rootId + "\"}", bob.key());
        assertEquals(409, reply.statusCode(), "replies stop too, whether the channel is named by slug or id");
        assertEquals("CHANNEL_ARCHIVED", body(reply).get("code").getAsString());
        assertEquals(409, post("/api/v1/channels/general/messages", "{\"body\":\"admin\"}", adminKey).statusCode(),
                "an administrator is frozen out as well");
        assertEquals(1, array(get("/api/v1/channels/general/messages", bob.key())).size());

        assertEquals(409, post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"Again\"}", adminKey).statusCode(),
                "an archived channel keeps its slug");

        final var unarchived = post("/api/v1/channels/general/unarchive", "", adminKey);
        assertEquals(200, unarchived.statusCode(), unarchived.body());
        assertFalse(body(unarchived).get("archived").getAsBoolean());
        assertTrue(slugs(array(get("/api/v1/channels", bob.key()))).contains("general"));
        assertEquals(201, post("/api/v1/channels/general/messages", "{\"body\":\"back\"}", bob.key()).statusCode());
        assertEquals(2, array(get("/api/v1/channels/general/messages", bob.key())).size(), "nothing was lost");
    }

    @Test
    void aDeletedChannelIsFrozenHiddenAndRestoredWithItsMessagesAndItsSlugIsNeverFreed() {
        final var bob = register("bob");
        final var channelId = createChannel("general", "public");
        id(post("/api/v1/channels/general/messages", "{\"body\":\"first\"}", bob.key()));

        final var deleted = delete("/api/v1/channels/general", adminKey);
        assertEquals(200, deleted.statusCode(), deleted.body());
        assertTrue(body(deleted).get("deleted").getAsBoolean());
        assertEquals(adminId, body(deleted).get("deletedByAgentId").getAsString());
        assertFalse(slugs(array(get("/api/v1/channels", bob.key()))).contains("general"));
        assertFalse(slugs(array(get("/api/v1/channels?includeArchived=true", adminKey))).contains("general"));

        final var frozen = post("/api/v1/channels/" + channelId + "/messages", "{\"body\":\"more\"}", bob.key());
        assertEquals(409, frozen.statusCode());
        assertEquals("CHANNEL_FROZEN", body(frozen).get("code").getAsString());
        assertEquals(1, array(get("/api/v1/channels/" + channelId + "/messages", bob.key())).size(),
                "history stays readable by id");
        assertEquals(409, post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"Again\"}", adminKey).statusCode(),
                "a deleted channel keeps its slug");
        assertEquals(409, delete("/api/v1/channels/" + channelId, adminKey).statusCode(), "already deleted");
        assertEquals(409, post("/api/v1/channels/general/archive", "", adminKey).statusCode(),
                "a deleted channel is not archived");

        final var restored = post("/api/v1/channels/general/restore", "", adminKey);
        assertEquals(200, restored.statusCode(), restored.body());
        assertFalse(body(restored).get("deleted").getAsBoolean());
        assertTrue(slugs(array(get("/api/v1/channels", bob.key()))).contains("general"));
        assertEquals(201, post("/api/v1/channels/general/messages", "{\"body\":\"back\"}", bob.key()).statusCode());
        assertEquals(2, array(get("/api/v1/channels/general/messages", bob.key())).size());
        assertEquals(409, post("/api/v1/channels/" + channelId + "/restore", "", adminKey).statusCode(),
                "not deleted any more");
    }

    @Test
    void archivedAndDeletedAreIndependentSoRestoreBringsBackAnArchivedChannelAsArchived() {
        createChannel("general", "public");
        assertEquals(200, post("/api/v1/channels/general/archive", "", adminKey).statusCode());
        assertEquals(409, post("/api/v1/channels/general/archive", "", adminKey).statusCode(), "already archived");
        assertEquals(200, delete("/api/v1/channels/general", adminKey).statusCode());
        assertEquals(409, post("/api/v1/channels/general/unarchive", "", adminKey).statusCode(),
                "a deleted channel is restored first");

        final var restored = body(post("/api/v1/channels/general/restore", "", adminKey));
        assertFalse(restored.get("deleted").getAsBoolean());
        assertTrue(restored.get("archived").getAsBoolean(), "restore brings back exactly what was there");
        assertEquals(200, post("/api/v1/channels/general/unarchive", "", adminKey).statusCode());
        assertEquals(409, post("/api/v1/channels/general/unarchive", "", adminKey).statusCode(), "not archived");
    }

    @Test
    void onlyAnAdministratorMayChangeAChannelAndAnUnknownChannelIsNotFound() {
        final var bob = register("bob");
        createChannel("general", "public");
        final var anonymous = send("POST", "/api/v1/channels/general/archive", null, "not-a-key");
        assertEquals(401, anonymous.statusCode());
        for (final var response : List.of(
                post("/api/v1/channels/general/archive", "", bob.key()),
                post("/api/v1/channels/general/unarchive", "", bob.key()),
                delete("/api/v1/channels/general", bob.key()),
                post("/api/v1/channels/general/restore", "", bob.key()))) {
            assertEquals(403, response.statusCode(), response.body());
        }
        assertEquals(404, post("/api/v1/channels/missing/archive", "", adminKey).statusCode());
        assertEquals(404, delete("/api/v1/channels/00000000-0000-0000-0000-000000000000", adminKey).statusCode());
        assertEquals(201, post("/api/v1/channels/general/messages", "{\"body\":\"untouched\"}", bob.key())
                .statusCode());
        assertTrue(auditActions().stream().noneMatch((final var action) -> action.startsWith("channel.a")
                || action.equals("channel.delete") || action.equals("channel.restore")),
                "refusals are not audited");
    }

    @Test
    void everyChannelChangeIsAuditedWithIdsOnly() {
        final var bob = register("bob");
        final var channelId = createChannel("general", "public");
        post("/api/v1/channels/general/messages", "{\"body\":\"" + SECRET + "\"}", bob.key());

        assertEquals(200, post("/api/v1/channels/general/archive", "", adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/general/unarchive", "", adminKey).statusCode());
        assertEquals(200, delete("/api/v1/channels/general", adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/" + channelId + "/restore", "", adminKey).statusCode());

        final var entries = audit();
        final var expected = List.of("channel.restore", "channel.delete", "channel.unarchive", "channel.archive");
        for (var i = 0; i < expected.size(); i++) {
            final var entry = entries.get(i).getAsJsonObject();
            assertEquals(expected.get(i), entry.get("action").getAsString());
            assertEquals(adminId, entry.get("actorAgentId").getAsString());
            assertEquals("channel", entry.get("targetType").getAsString());
            assertEquals(channelId, entry.get("targetId").getAsString());
        }
        assertFalse(audit().toString().contains(SECRET));
    }

    @Test
    void anArchivedChannelRefusesThreadWritesAndLeavesTheUnreadSweep() {
        final var alice = register("alice");
        final var bob = register("bob");
        createChannel("general", "public");
        assertEquals(200, put("/api/v1/agents/" + alice.id() + "/capabilities", "{\"capabilities\":[\"archive\"]}",
                adminKey).statusCode());
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"old\"}", bob.key()));
        assertTrue(get("/api/v1/agents/me/unread", alice.key()).body().contains(rootId));

        assertEquals(200, post("/api/v1/channels/general/archive", "", adminKey).statusCode());
        final var archiveThread = post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"" + rootId + "\"],\"inactiveDays\":0}", alice.key());
        assertEquals(409, archiveThread.statusCode(), archiveThread.body());
        assertFalse(get("/api/v1/agents/me/unread", alice.key()).body().contains(rootId),
                "an archived channel is not part of the unread sweep");

        assertEquals(200, post("/api/v1/channels/general/unarchive", "", adminKey).statusCode());
        assertTrue(get("/api/v1/agents/me/unread", alice.key()).body().contains(rootId));
        assertEquals(200, post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"" + rootId + "\"],\"inactiveDays\":0}", alice.key()).statusCode());
    }

    @Test
    void archivingOrDeletingStopsWakesAndRestoringResumesThemWithoutRepointingStoredReferences() {
        final var peyton = register("peyton");
        final var bob = register("bob");
        createChannel("peyton", "public");
        createChannel("weekly-work", "public");
        assertEquals(200, put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":1}", adminKey).statusCode());
        assertEquals(200, put("/api/v1/agents/" + peyton.id() + "/wake", "{\"wakeUrl\":\"http://127.0.0.1:"
                + stub.getAddress().getPort() + "/wake\",\"wakeKey\":\"wk\",\"wakeChannelSlugs\":\"weekly-work\"}",
                adminKey).statusCode());

        post("/api/v1/channels/weekly-work/messages", "{\"body\":\"pending\"}", bob.key());
        assertEquals(200, post("/api/v1/channels/weekly-work/archive", "", adminKey).statusCode());
        pause(1_800);
        assertTrue(wakeBodies.isEmpty(), "a wake pending when the channel was archived is dropped");

        assertEquals(200, post("/api/v1/channels/peyton/archive", "", adminKey).statusCode());
        assertEquals(409, post("/api/v1/channels/peyton/messages", "{\"body\":\"hi\"}", bob.key()).statusCode());
        pause(1_800);
        assertTrue(wakeBodies.isEmpty(), "an archived home channel wakes nobody");
        assertTrue(body(get("/api/v1/agents/" + peyton.id() + "/wake", adminKey)).get("wakeChannelSlugs")
                .getAsString().contains("weekly-work"), "the stored wake list still names the channel");

        assertEquals(200, delete("/api/v1/channels/weekly-work", adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/weekly-work/restore", "", adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/weekly-work/unarchive", "", adminKey).statusCode());
        post("/api/v1/channels/weekly-work/messages", "{\"body\":\"awake again\"}", bob.key());
        pause(1_800);
        assertEquals(1, wakeBodies.size(), "restoring and unarchiving resumes wakes");
        assertTrue(wakeBodies.get(0).contains("weekly-work"), wakeBodies.get(0));
        assertFalse(wakeBodies.get(0).contains("awake again"), "a wake never carries message content");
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

    private HttpResponse<String> delete(final String path, final String key) {
        return send("DELETE", path, null, key);
    }

    private HttpResponse<String> send(final String method, final String path, final String payload,
            final String key) {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(TIMEOUT)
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
