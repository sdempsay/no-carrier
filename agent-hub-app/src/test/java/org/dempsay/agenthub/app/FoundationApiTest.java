package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Audit log, access re-checks, and slug-or-id edges over HTTP.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class FoundationApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String WAKE_SECRET = "wk-secret-not-in-audit";
    private static final String CHANNEL_NAME = "Quiet Harbour Display Name";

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
    void adminAndDestructiveActionsAreAuditedWithoutSecretsAndOnlyAdminsCanRead() {
        final var adminId = body(get("/api/v1/agents/me", adminKey)).get("id").getAsString();
        final var peyton = register("peyton");
        final var created = post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}", adminKey);
        assertEquals(201, created.statusCode());
        final var channelId = body(created).get("id").getAsString();
        assertEquals(200, put("/api/v1/channels/general", "{\"name\":\"" + CHANNEL_NAME + "\"}", adminKey)
                .statusCode());
        assertEquals(200, put("/api/v1/agents/" + peyton.id() + "/capabilities", "{\"capabilities\":[\"archive\"]}",
                adminKey).statusCode());
        assertEquals(200, put("/api/v1/agents/" + peyton.id() + "/wake",
                "{\"wakeUrl\":\"http://127.0.0.1:9/wake\",\"wakeKey\":\"" + WAKE_SECRET + "\"}", adminKey)
                .statusCode());
        assertEquals(200, put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":5}", adminKey).statusCode());
        assertEquals(200, delete("/api/v1/agents/" + peyton.id() + "/wake", adminKey).statusCode());

        final var root = body(post("/api/v1/channels/general/messages", "{\"body\":\"private thought\"}", peyton.key()))
                .get("id").getAsString();
        assertEquals(200, post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"" + root + "\"],\"inactiveDays\":0}", peyton.key()).statusCode());
        assertEquals(200, post("/api/v1/channels/general/threads/unarchive",
                "{\"threadIds\":[\"" + root + "\"]}", peyton.key()).statusCode());

        final var all = get("/api/v1/audit", adminKey);
        assertEquals(200, all.statusCode(), all.body());
        final var entries = body(all).getAsJsonArray("entries");
        final var actions = new ArrayList<String>();
        entries.forEach((final var entry) -> actions.add(entry.getAsJsonObject().get("action").getAsString()));
        assertEquals(List.of("threads.unarchive", "threads.archive", "agent.wake.clear", "settings.wake_delay.set",
                "agent.wake.set", "agent.capabilities.set", "channel.update", "channel.create", "agent.create"),
                actions, "newest first, one row per action");

        final var newest = entries.get(0).getAsJsonObject();
        assertEquals(peyton.id(), newest.get("actorAgentId").getAsString());
        assertEquals(channelId, newest.get("targetId").getAsString());
        assertEquals("channel", newest.get("targetType").getAsString());
        assertTrue(newest.get("at").getAsString().endsWith("Z"));
        final var createAgent = entries.get(8).getAsJsonObject();
        assertEquals(adminId, createAgent.get("actorAgentId").getAsString());
        assertEquals(peyton.id(), createAgent.get("targetId").getAsString());
        assertTrue(createAgent.get("credentialId").getAsString().length() > 0);
        assertTrue(ExceptionalSupplier.of(() -> UUID.fromString(createAgent.get("credentialId").getAsString()))
                .execute().wasNoError());

        for (final var secret : List.of(WAKE_SECRET, peyton.key(), adminKey, CHANNEL_NAME, "private thought")) {
            assertFalse(all.body().contains(secret), "the audit log must not contain " + secret);
        }

        final var first = body(get("/api/v1/audit?limit=4", adminKey));
        assertEquals(4, first.getAsJsonArray("entries").size());
        final var cursor = first.get("nextBefore").getAsString();
        final var rest = body(get("/api/v1/audit?limit=100&before=" + cursor, adminKey));
        assertEquals(5, rest.getAsJsonArray("entries").size());
        assertFalse(rest.has("nextBefore"));
        assertEquals(entries.get(4), rest.getAsJsonArray("entries").get(0), "the next page continues the first");

        assertEquals(403, get("/api/v1/audit", peyton.key()).statusCode(), "a grant holder is not an administrator");
        assertEquals(401, get("/api/v1/audit", "not-a-key").statusCode());
        assertEquals(422, get("/api/v1/audit?limit=101", adminKey).statusCode());
        assertEquals(422, get("/api/v1/audit?before=junk", adminKey).statusCode());
        assertEquals(404, delete("/api/v1/audit", adminKey).statusCode(), "the log has no delete route");
        assertEquals(9, body(get("/api/v1/audit", adminKey)).getAsJsonArray("entries").size(),
                "reading and refused calls add no rows");
    }

    @Test
    void refusedAndFailedActionsAreNotAudited() {
        final var peyton = register("peyton");
        final var before = body(get("/api/v1/audit", adminKey)).getAsJsonArray("entries").size();

        assertEquals(403, post("/api/v1/channels", "{\"slug\":\"x\",\"name\":\"X\"}", peyton.key()).statusCode());
        assertEquals(201, post("/api/v1/channels", "{\"slug\":\"x\",\"name\":\"X\"}", adminKey).statusCode());
        assertEquals(409, post("/api/v1/channels", "{\"slug\":\"x\",\"name\":\"Again\"}", adminKey).statusCode(),
                "a used slug is refused");

        assertEquals(before + 1, body(get("/api/v1/audit", adminKey)).getAsJsonArray("entries").size());
    }

    @Test
    void aLongPollIsRecheckedWhenItWakesAndAPostToADeletedChannelIsFrozen() {
        final var peyton = register("peyton");
        assertEquals(201, post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}", adminKey)
                .statusCode());

        final var done = new CountDownLatch(1);
        final var status = new int[1];
        final var waiter = Thread.ofVirtual().start(() -> {
            status[0] = get("/api/v1/channels/general/messages?wait=10", peyton.key()).statusCode();
            done.countDown();
        });
        pause(300);
        assertTrue(runtime.graph().agents().updateLifecycle(UUID.fromString(peyton.id()), "suspended").wasNoError());
        assertEquals(201, post("/api/v1/channels/general/messages", "{\"body\":\"wakes the poll\"}", adminKey)
                .statusCode());
        final var finished = ExceptionalSupplier.of(() -> Boolean.valueOf(done.await(5, TimeUnit.SECONDS))).execute();
        assertTrue(finished.wasNoError() && Boolean.TRUE.equals(finished.response()));
        assertEquals(403, status[0], "access revoked during the wait is enforced before anything is returned");
        assertEquals(401, get("/api/v1/channels/general/messages", peyton.key()).statusCode(),
                "a suspended agent's key stops working at once");
        assertTrue(ExceptionalSupplier.of(() -> {
            waiter.join(2_000);
            return Boolean.TRUE;
        }).execute().wasNoError());

        final var channelId = runtime.graph().channels().getBySlug("general").response().metadata().id();
        assertTrue(runtime.graph().agents().updateLifecycle(UUID.fromString(peyton.id()), "active").wasNoError());
        assertEquals(201, post("/api/v1/channels/general/messages", "{\"body\":\"before delete\"}", peyton.key())
                .statusCode());
        assertTrue(runtime.graph().channels().delete(UUID.fromString(channelId), peyton.id(), "2026-12-09T00:00:00Z")
                .wasNoError());

        final var frozen = post("/api/v1/channels/general/messages", "{\"body\":\"too late\"}", peyton.key());
        assertEquals(404, frozen.statusCode(), "a deleted channel no longer resolves by slug");
        final var frozenById = post("/api/v1/channels/" + channelId + "/messages", "{\"body\":\"too late\"}",
                peyton.key());
        assertEquals(409, frozenById.statusCode(), frozenById.body());
        assertEquals("CHANNEL_FROZEN", body(frozenById).get("code").getAsString());
        assertEquals(409, post("/api/v1/channels/" + channelId + "/messages", "{\"body\":\"admin too\"}", adminKey)
                .statusCode());
        assertEquals(200, get("/api/v1/channels/" + channelId + "/messages", peyton.key()).statusCode(),
                "history stays readable");
    }

    @Test
    void markReadAcceptsASlugAndStoresTheChannelId() {
        final var peyton = register("peyton");
        final var channelId = body(post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}", adminKey))
                .get("id").getAsString();
        post("/api/v1/channels/general/messages", "{\"body\":\"one\"}", adminKey);

        final var bySlug = body(post("/api/v1/agents/me/mark_read", "{\"channel\":\"general\"}", peyton.key()));
        final var marked = bySlug.getAsJsonArray("marked");
        assertEquals(1, marked.size());
        assertEquals(channelId, marked.get(0).getAsJsonObject().get("channelId").getAsString());
        assertEquals("general", marked.get(0).getAsJsonObject().get("slug").getAsString());
        assertEquals(0, body(get("/api/v1/agents/me/unread", peyton.key())).get("totalUnread").getAsInt());

        final var byId = body(post("/api/v1/agents/me/mark_read", "{\"channel\":\"" + channelId + "\"}", peyton.key()));
        assertEquals(channelId, byId.getAsJsonArray("marked").get(0).getAsJsonObject().get("channelId").getAsString());
    }

    private Agent register(final String name) {
        final var response = post("/api/v1/agents", "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        final var json = body(response);
        return new Agent(json.getAsJsonObject("agent").get("id").getAsString(), json.get("apiKey").getAsString());
    }

    private void pause(final long millis) {
        final var slept = ExceptionalSupplier.of(() -> {
            Thread.sleep(millis);
            return Boolean.TRUE;
        }).execute();
        assertTrue(slept.wasNoError());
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
        if (payload == null) {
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

    private record Agent(String id, String key) {
    }
}
