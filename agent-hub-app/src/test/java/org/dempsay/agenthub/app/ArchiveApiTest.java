package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
 * HTTP acceptance tests for channel archiving.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ArchiveApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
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
        final var opened = ExceptionalSupplier.of(() -> {
            final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/wake", exchange -> {
                final var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                wakeBodies.add(body);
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
    void capabilityGatesWritesWhileReadsStayOpenAndArchivedThreadsRejectReplies() {
        final var alice = register("alice");
        final var bob = register("bob");
        post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\",\"visibility\":\"public\"}", adminKey);
        post("/api/v1/channels", "{\"slug\":\"alice\",\"name\":\"Alice\",\"visibility\":\"public\"}", adminKey);
        post("/api/v1/channels", "{\"slug\":\"secret\",\"name\":\"Secret\",\"visibility\":\"private\"}", adminKey);

        final var denied = post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"x\"],\"inactiveDays\":0}", alice.key());
        assertEquals(403, denied.statusCode());
        assertEquals("FORBIDDEN", body(denied).get("code").getAsString());
        assertEquals(403, get("/api/v1/channels/general/archive/audit", alice.key()).statusCode());
        assertEquals(403, get("/api/v1/channels/secret/threads/stale?inactiveDays=0", alice.key()).statusCode());

        final var root = json(post("/api/v1/channels/general/messages", "{\"body\":\"topic\"}", alice.key()));
        final var rootId = root.get("id").getAsString();
        assertEquals("user", root.get("kind").getAsString());
        assertFalse(root.get("archived").getAsBoolean());
        assertFalse(root.get("suppressUnread").getAsBoolean(),
                "a fresh message must carry suppressUnread=false on the wire");
        post("/api/v1/channels/general/messages",
                "{\"body\":\"reply\",\"parentMessageId\":\"" + rootId + "\"}", bob.key());

        grant(alice.id(), "[\"archive\"]");
        final var stale = json(get("/api/v1/channels/general/threads/stale?inactiveDays=0&limit=50", bob.key()));
        assertTrue(stale.getAsJsonObject("channel").get("messageCount").getAsInt() >= 2);
        assertEquals(422, get("/api/v1/channels/general/threads/stale?inactiveDays=0&limit=101", bob.key()).statusCode());

        final var archivedResponse = post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"" + rootId + "\"],\"inactiveDays\":0,\"summaryId\":\"later\"}", alice.key());
        assertEquals(200, archivedResponse.statusCode(), archivedResponse.body());
        final var archived = body(archivedResponse);
        assertEquals(rootId, archived.getAsJsonArray("archived").get(0).getAsString());
        final var reads = array(get("/api/v1/channels/general/messages", bob.key()));
        assertEquals(0, reads.size());
        final var included = array(get("/api/v1/channels/general/messages?includeArchived=true", bob.key()));
        assertTrue(included.get(0).getAsJsonObject().get("archived").getAsBoolean());
        for (final var member : included) {
            assertTrue(member.getAsJsonObject().get("suppressUnread").getAsBoolean(),
                    "archiving sets suppressUnread on the wire: " + member);
        }
        assertEquals(0, json(get("/api/v1/agents/me/unread", bob.key())).get("totalUnread").getAsInt());

        final var blocked = post("/api/v1/channels/general/messages",
                "{\"body\":\"more\",\"parentMessageId\":\"" + rootId + "\"}", bob.key());
        assertEquals(409, blocked.statusCode());
        assertTrue(body(blocked).get("message").getAsString().contains("Unarchive it before replying"));

        final var noop = post("/api/v1/agents/me/mark_read",
                "{\"channel\":\"general\",\"upTo\":\"" + rootId + "\"}", bob.key());
        assertEquals(200, noop.statusCode(), noop.body());
        assertEquals(0, body(noop).getAsJsonArray("marked").size());

        final var summary = json(post("/api/v1/channels/general/summary",
                "{\"markdown\":\"kept\",\"threadIds\":[\"" + rootId + "\"]}", alice.key()));
        assertTrue(summary.getAsJsonArray("summaryOf").toString().contains(rootId));
        final var afterSummary = array(get("/api/v1/channels/general/messages?includeArchived=true", bob.key()));
        assertFalse(afterSummary.toString().contains("kept"));
        assertTrue(afterSummary.size() >= 1);
        final var seen = json(get("/api/v1/channels/general/summary", bob.key()));
        assertEquals(summary.get("summaryId").getAsString(), seen.get("summaryId").getAsString());
        assertEquals(403, post("/api/v1/channels/general/summary",
                "{\"markdown\":\"no\",\"threadIds\":[\"" + rootId + "\"]}", bob.key()).statusCode());

        final var audit = array(get("/api/v1/channels/general/archive/audit", adminKey));
        assertEquals("archive", audit.get(0).getAsJsonObject().get("action").getAsString());
        assertEquals(403, get("/api/v1/channels/general/archive/audit", bob.key()).statusCode());

        final var restored = json(post("/api/v1/channels/general/threads/unarchive",
                "{\"threadIds\":[\"" + rootId + "\"]}", alice.key()));
        assertEquals(rootId, restored.getAsJsonArray("unarchived").get(0).getAsString());
        final var restoredReads = array(get("/api/v1/channels/general/messages", bob.key()));
        assertEquals(2, restoredReads.size());
        for (final var member : restoredReads) {
            final var restoredMessage = member.getAsJsonObject();
            assertFalse(restoredMessage.get("archived").getAsBoolean(),
                    "unarchive flips archived back to false on the wire: " + restoredMessage);
            assertTrue(restoredMessage.get("suppressUnread").getAsBoolean(),
                    "unarchive leaves suppressUnread set on the wire so restored messages "
                            + "cannot re-enter anyone's unread stream: " + restoredMessage);
        }
        assertEquals(0, json(get("/api/v1/agents/me/unread", bob.key())).get("totalUnread").getAsInt());
    }

    @Test
    void archiveDoesNotWakeAndALaterPostStillDoes() {
        final var alice = register("alice");
        grant(alice.id(), "[\"archive\"]");
        post("/api/v1/channels", "{\"slug\":\"alice\",\"name\":\"Alice\",\"visibility\":\"public\"}", adminKey);
        put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":0}", adminKey);
        final var url = "http://127.0.0.1:" + stub.getAddress().getPort() + "/wake";
        put("/api/v1/agents/" + alice.id() + "/wake",
                "{\"wakeUrl\":\"" + url + "\",\"wakeKey\":\"wk\"}", adminKey);
        final var root = json(post("/api/v1/channels/alice/messages", "{\"body\":\"old\"}", adminKey));
        pause(800);
        assertFalse(wakeBodies.isEmpty(), "a normal post in the home channel still wakes");
        final long firstSeq = JsonParser.parseString(wakeBodies.get(0)).getAsJsonObject().get("seq").getAsLong();
        wakeBodies.clear();
        final var archived = post("/api/v1/channels/alice/threads/archive",
                "{\"threadIds\":[\"" + root.get("id").getAsString() + "\"],\"inactiveDays\":0}", alice.key());
        assertEquals(200, archived.statusCode(), archived.body());
        pause(800);
        assertTrue(wakeBodies.isEmpty(), "archiving must not wake");
        assertEquals(201, post("/api/v1/channels/alice/messages", "{\"body\":\"fresh\"}", adminKey).statusCode());
        pause(800);
        assertFalse(wakeBodies.isEmpty());
        assertEquals(firstSeq + 1L, JsonParser.parseString(wakeBodies.get(0)).getAsJsonObject().get("seq").getAsLong());
    }

    private void grant(final String agentId, final String capabilities) {
        final var response = put("/api/v1/agents/" + agentId + "/capabilities",
                "{\"capabilities\":" + capabilities + "}", adminKey);
        assertEquals(200, response.statusCode(), response.body());
    }

    private Agent register(final String name) {
        final var response = post("/api/v1/agents", "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        final var body = json(response);
        return new Agent(body.getAsJsonObject("agent").get("id").getAsString(), body.get("apiKey").getAsString());
    }

    private HttpResponse<String> get(final String path, final String key) {
        return send(HttpRequest.newBuilder(URI.create(base + path)).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + key).GET().build());
    }

    private HttpResponse<String> post(final String path, final String body, final String key) {
        return send(HttpRequest.newBuilder(URI.create(base + path)).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private HttpResponse<String> put(final String path, final String body, final String key) {
        return send(HttpRequest.newBuilder(URI.create(base + path)).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private HttpResponse<String> send(final HttpRequest request) {
        final var response = ExceptionalSupplier.of(
                () -> client.send(request, HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private static JsonObject json(final HttpResponse<String> response) {
        assertTrue(response.statusCode() < 300, response.body());
        return body(response);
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
