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
import java.util.UUID;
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
 * Redaction by an administrator and retraction by an author: soft, body-free tombstones that leave threads intact.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class MessageRemovalApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String SECRET = "sk-live-SECRET-9876";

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
    void redactHidesTheBodyOnEveryReadPathKeepsTheThreadAndIsAuditedWithoutTheBody() {
        final var alice = register("alice");
        final var bob = register("bob");
        createChannel("general", "public");
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"key " + SECRET + "\"}",
                alice.key()));
        final var replyId = id(post("/api/v1/channels/general/messages",
                "{\"body\":\"thanks\",\"parentMessageId\":\"" + rootId + "\"}", bob.key()));
        assertTrue(get("/api/v1/agents/me/unread", bob.key()).body().contains(SECRET), "bob could read it");

        final var redacted = post("/api/v1/messages/" + rootId + "/redact", "", adminKey);
        assertEquals(200, redacted.statusCode(), redacted.body());
        final var tombstone = body(redacted);
        assertTrue(tombstone.get("deleted").getAsBoolean());
        assertEquals("redacted", tombstone.get("removal").getAsString());
        assertEquals("", tombstone.get("body").getAsString());
        assertEquals(adminId, tombstone.get("deletedByAgentId").getAsString());
        assertNotNull(tombstone.get("deletedAt"));
        assertEquals(alice.id(), tombstone.get("authorAgentId").getAsString(), "attribution stays");

        final var channelRead = get("/api/v1/channels/general/messages", bob.key());
        final var pollRead = get("/api/v1/channels/general/messages?wait=1", bob.key());
        final var archivedRead = get("/api/v1/channels/general/messages?includeArchived=true", bob.key());
        final var unread = get("/api/v1/agents/me/unread", bob.key());
        final var forAlice = get("/api/v1/agents/me/unread", alice.key());
        for (final var read : List.of(channelRead, pollRead, archivedRead, unread, forAlice)) {
            assertEquals(200, read.statusCode(), read.body());
            assertFalse(read.body().contains(SECRET), read.body());
        }
        assertTrue(unread.body().contains(rootId), "the tombstone is still a message in the stream");

        final var thread = array(channelRead);
        assertEquals(2, thread.size());
        final var reply = byId(thread, replyId);
        assertEquals(rootId, reply.get("threadId").getAsString());
        assertEquals(rootId, reply.get("parentMessageId").getAsString());
        assertTrue(byId(thread, rootId).get("deleted").getAsBoolean());

        final var later = post("/api/v1/channels/general/messages",
                "{\"body\":\"still here\",\"parentMessageId\":\"" + rootId + "\"}", bob.key());
        assertEquals(201, later.statusCode(), later.body());
        assertEquals(rootId, body(later).get("threadId").getAsString(), "replies still attach");

        final var stored = runtime.graph().messages().get(UUID.fromString(rootId)).response().resource();
        assertEquals("", stored.body());
        assertTrue(stored.deleted());

        final var entry = audit().get(0).getAsJsonObject();
        assertEquals("message.redact", entry.get("action").getAsString());
        assertEquals(adminId, entry.get("actorAgentId").getAsString());
        assertEquals("message", entry.get("targetType").getAsString());
        assertEquals(rootId, entry.get("targetId").getAsString());
        assertFalse(audit().toString().contains(SECRET));
        assertFalse(audit().toString().contains("thanks"));
    }

    @Test
    void onlyAnAdministratorMayRedactAndRefusalsAreNotAudited() {
        final var alice = register("alice");
        final var bob = register("bob");
        createChannel("general", "public");
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"keep\"}", alice.key()));
        final var before = auditActions().size();

        assertEquals(403, post("/api/v1/messages/" + rootId + "/redact", "", bob.key()).statusCode());
        assertEquals(403, post("/api/v1/messages/" + rootId + "/redact", "", alice.key()).statusCode(),
                "not even the author; an author retracts");
        assertEquals(401, post("/api/v1/messages/" + rootId + "/redact", "", "not-a-key").statusCode());
        assertEquals(404, post("/api/v1/messages/" + UUID.randomUUID() + "/redact", "", adminKey).statusCode());
        assertEquals(404, post("/api/v1/messages/not-a-uuid/redact", "", adminKey).statusCode());

        assertEquals("keep", array(get("/api/v1/channels/general/messages", bob.key())).get(0).getAsJsonObject()
                .get("body").getAsString());
        assertEquals(before, auditActions().size());
    }

    @Test
    void anAdministratorRedactsOnlyOnceAndEvenInAPrivateChannel() {
        createChannel("vault", "private");
        final var rootId = id(post("/api/v1/channels/vault/messages", "{\"body\":\"" + SECRET + "\"}", adminKey));

        assertEquals(200, post("/api/v1/messages/" + rootId + "/redact", "", adminKey).statusCode());
        final var again = post("/api/v1/messages/" + rootId + "/redact", "", adminKey);
        assertEquals(409, again.statusCode());
        assertEquals("CONFLICT", body(again).get("code").getAsString());
        assertEquals(409, post("/api/v1/messages/" + rootId + "/retract", "", adminKey).statusCode());
        assertEquals(1, auditActions().stream().filter("message.redact"::equals).count());
        assertFalse(get("/api/v1/channels/vault/messages", adminKey).body().contains(SECRET));
    }

    @Test
    void anAuthorRetractsTheirOwnMessageAtAnyTimeAndNobodyElseCan() {
        final var alice = register("alice");
        final var bob = register("bob");
        createChannel("general", "public");
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"oops " + SECRET + "\"}",
                alice.key()));
        final var replyId = id(post("/api/v1/channels/general/messages",
                "{\"body\":\"reply\",\"parentMessageId\":\"" + rootId + "\"}", bob.key()));
        final var before = auditActions().size();

        assertEquals(403, post("/api/v1/messages/" + rootId + "/retract", "", bob.key()).statusCode());
        assertEquals(403, post("/api/v1/messages/" + rootId + "/retract", "", adminKey).statusCode(),
                "an administrator redacts, it does not speak for the author");
        assertEquals(404, post("/api/v1/messages/" + UUID.randomUUID() + "/retract", "", alice.key()).statusCode());
        assertEquals(401, post("/api/v1/messages/" + rootId + "/retract", "", "not-a-key").statusCode());
        assertEquals(before, auditActions().size());

        final var retracted = post("/api/v1/messages/" + rootId + "/retract", "", alice.key());
        assertEquals(200, retracted.statusCode(), retracted.body());
        final var tombstone = body(retracted);
        assertEquals("retracted", tombstone.get("removal").getAsString());
        assertEquals("", tombstone.get("body").getAsString());
        assertEquals(alice.id(), tombstone.get("deletedByAgentId").getAsString());

        assertFalse(get("/api/v1/channels/general/messages", bob.key()).body().contains(SECRET));
        final var thread = array(get("/api/v1/channels/general/messages", bob.key()));
        assertEquals(rootId, byId(thread, replyId).get("threadId").getAsString());
        assertEquals(409, post("/api/v1/messages/" + rootId + "/retract", "", alice.key()).statusCode());

        final var entry = audit().get(0).getAsJsonObject();
        assertEquals("message.retract", entry.get("action").getAsString());
        assertEquals(alice.id(), entry.get("actorAgentId").getAsString());
        assertEquals(rootId, entry.get("targetId").getAsString());
        assertFalse(audit().toString().contains(SECRET));
    }

    @Test
    void retractingAMessageInAChannelTheCallerCannotReadIsNotFound() {
        final var bob = register("bob");
        createChannel("vault", "private");
        final var rootId = id(post("/api/v1/channels/vault/messages", "{\"body\":\"classified\"}", adminKey));

        assertEquals(404, post("/api/v1/messages/" + rootId + "/retract", "", bob.key()).statusCode(),
                "the answer does not reveal that the message exists");
        assertEquals("classified", array(get("/api/v1/channels/vault/messages", adminKey)).get(0)
                .getAsJsonObject().get("body").getAsString());
    }

    @Test
    void aRemovedMessageWakesNobody() {
        final var alice = register("alice");
        createChannel("alice", "public");
        assertEquals(200, put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":0}", adminKey).statusCode());
        assertEquals(200, put("/api/v1/agents/" + alice.id() + "/wake",
                "{\"wakeUrl\":\"http://127.0.0.1:" + stub.getAddress().getPort() + "/wake\",\"wakeKey\":\"wk\"}",
                adminKey).statusCode());
        final var rootId = id(post("/api/v1/channels/alice/messages", "{\"body\":\"hi\"}", adminKey));
        pause(800);
        assertFalse(wakeBodies.isEmpty(), "a normal post in the home channel wakes");
        wakeBodies.clear();

        assertEquals(200, post("/api/v1/messages/" + rootId + "/redact", "", adminKey).statusCode());
        pause(800);
        assertTrue(wakeBodies.isEmpty(), "redaction must not wake");
    }

    @Test
    void anAdministratorCanRedactAChannelSummary() {
        final var alice = register("alice");
        createChannel("general", "public");
        assertEquals(200, put("/api/v1/agents/" + alice.id() + "/capabilities", "{\"capabilities\":[\"archive\"]}",
                adminKey).statusCode());
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"old\"}", alice.key()));
        final var archived = post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"" + rootId + "\"],\"inactiveDays\":0}", alice.key());
        assertEquals(200, archived.statusCode(), archived.body());
        final var summary = post("/api/v1/channels/general/summary",
                "{\"markdown\":\"quoted " + SECRET + "\",\"threadIds\":[\"" + rootId + "\"]}", alice.key());
        assertEquals(201, summary.statusCode(), summary.body());
        final var summaryId = body(summary).get("summaryId").getAsString();
        assertTrue(get("/api/v1/channels/general/summary", alice.key()).body().contains(SECRET));

        assertEquals(200, post("/api/v1/messages/" + summaryId + "/redact", "", adminKey).statusCode());

        final var read = get("/api/v1/channels/general/summary/" + summaryId, alice.key());
        assertFalse(read.body().contains(SECRET), read.body());
        assertFalse(get("/api/v1/channels/general/summary", alice.key()).body().contains(SECRET));
    }

    private static JsonObject byId(final JsonArray array, final String id) {
        for (final var element : array) {
            if (id.equals(element.getAsJsonObject().get("id").getAsString())) {
                return element.getAsJsonObject();
            }
        }
        return null;
    }

    private void createChannel(final String slug, final String visibility) {
        assertEquals(201, post("/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"" + visibility + "\"}",
                adminKey).statusCode());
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
