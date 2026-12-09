package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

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
 * An agent that is not an administrator can read, replace, and clear its own extra wake channels with
 * its own key, only for channels it can read, and can touch nothing else on the wake record.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class SelfWakeChannelsApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String SECRET = "wk-secret-not-in-self-service";
    private static final String HEADER = "X-Private-Wake-Header";
    private static final String CHANNELS = "wakeChannelSlugs";

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
    private HttpServer stub;
    private final List<String> pings = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        final var started = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.inMemoryForTests(0))).execute();
        assertTrue(started.wasNoError());
        runtime = started.response();
        client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
        base = "http://127.0.0.1:" + runtime.port();
        adminKey = runtime.bootstrapAdminKey();
        assertNotNull(adminKey);
        final var opened = ExceptionalSupplier.of(() -> {
            final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/wake", (final var exchange) -> {
                final var handled = ExceptionalSupplier.of(() -> {
                    pings.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    exchange.sendResponseHeaders(204, -1);
                    exchange.close();
                    return Boolean.TRUE;
                }).execute();
                assertTrue(handled.wasNoError());
            });
            server.start();
            return server;
        }).execute();
        assertTrue(opened.wasNoError());
        stub = opened.response();
    }

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
        if (stub != null) {
            stub.stop(0);
        }
    }

    @Test
    void anAgentReadsReplacesAndClearsItsOwnListWithoutSeeingOrChangingAnythingElse() {
        final var peyton = register("peyton");
        createChannel("general", "public");
        createChannel("weekly", "public");
        adminSetWake(peyton.id(), "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeKey\":\"" + SECRET
                + "\",\"wakeHeaderName\":\"" + HEADER + "\",\"wakeCooldownSeconds\":120}");

        final var empty = get(wakePath(peyton), peyton.key());
        assertEquals(200, empty.statusCode(), empty.body());
        assertTrue(json(empty).get("wakeConfigured").getAsBoolean());
        assertNull(json(empty).get(CHANNELS));

        final var set = put(wakePath(peyton), "{\"wakeChannelSlugs\":\"General, weekly,general\"}", peyton.key());
        assertEquals(200, set.statusCode(), set.body());
        assertEquals("general,weekly", json(set).get(CHANNELS).getAsString(), "normalized, no duplicates");
        assertEquals("general,weekly", json(get(wakePath(peyton), peyton.key())).get(CHANNELS).getAsString());
        for (final var shown : List.of(empty.body(), set.body(), get(wakePath(peyton), peyton.key()).body())) {
            for (final var hidden : List.of(SECRET, HEADER, "wakeUrl", "wakeUrlHost", "wakeKey", "wakeHeaderName",
                    "wakeCooldownSeconds", "127.0.0.1")) {
                assertFalse(shown.contains(hidden), "a self-service response must not carry " + hidden);
            }
        }

        final var replaced = put(wakePath(peyton), "{\"wakeChannelSlugs\":\"weekly\"}", peyton.key());
        assertEquals("weekly", json(replaced).get(CHANNELS).getAsString());

        final var admin = json(get(wakePath(peyton), adminKey));
        assertEquals("weekly", admin.get(CHANNELS).getAsString());
        assertTrue(admin.get("wakeConfigured").getAsBoolean());
        assertEquals("127.0.0.1", admin.get("wakeUrlHost").getAsString());
        assertEquals(HEADER, admin.get("wakeHeaderName").getAsString());
        assertEquals(120, admin.get("wakeCooldownSeconds").getAsInt(), "a self-service write keeps the cooldown");

        final var blank = put(wakePath(peyton), "{\"wakeChannelSlugs\":\"\"}", peyton.key());
        assertEquals(200, blank.statusCode(), blank.body());
        assertNull(json(blank).get(CHANNELS), "an empty list clears the extra channels");
        final var afterBlank = json(get(wakePath(peyton), adminKey));
        assertTrue(afterBlank.get("wakeConfigured").getAsBoolean(), "the wake URL stays");
        assertEquals(120, afterBlank.get("wakeCooldownSeconds").getAsInt());

        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general\"}", peyton.key()).statusCode());
        final var deleted = delete(wakePath(peyton), peyton.key());
        assertEquals(200, deleted.statusCode(), deleted.body());
        assertNull(json(deleted).get(CHANNELS));
        assertTrue(json(get(wakePath(peyton), adminKey)).get("wakeConfigured").getAsBoolean(),
                "a self-service clear leaves the wake URL in place");
    }

    @Test
    void anUnreadableOrUnknownChannelIsRefusedByNameAndTheStoredListIsUnchanged() {
        final var peyton = register("peyton");
        createChannel("general", "public");
        createChannel("vault", "private");
        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general\"}", peyton.key()).statusCode());

        final var privateRefused = put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general,vault\"}", peyton.key());
        assertEquals(403, privateRefused.statusCode(), privateRefused.body());
        assertEquals("FORBIDDEN", json(privateRefused).get("code").getAsString());
        assertTrue(json(privateRefused).get("message").getAsString().contains("vault"));

        final var unknownRefused = put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general,nowhere\"}", peyton.key());
        assertEquals(403, unknownRefused.statusCode(), unknownRefused.body());
        assertTrue(json(unknownRefused).get("message").getAsString().contains("nowhere"));
        assertEquals(json(privateRefused).get("message").getAsString().replace("vault", "x"),
                json(unknownRefused).get("message").getAsString().replace("nowhere", "x"),
                "a private channel and a missing one are refused alike");

        assertEquals("general", json(get(wakePath(peyton), peyton.key())).get(CHANNELS).getAsString());
        assertEquals("general", json(get(wakePath(peyton), adminKey)).get(CHANNELS).getAsString());
        assertEquals(422, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"Not A Slug\"}", peyton.key()).statusCode());
        assertEquals(422, put(wakePath(peyton), "{}", peyton.key()).statusCode(),
                "the list is required, and a blank value is how it is cleared");
        assertEquals("general", json(get(wakePath(peyton), adminKey)).get(CHANNELS).getAsString());

        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general\"}", peyton.key()).statusCode(),
                "resubmitting what is already stored needs no new access check");
        final var adminAdds = put(wakePath(peyton),
                "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeChannelSlugs\":\"general,vault\"}", adminKey);
        assertEquals(200, adminAdds.statusCode(), "an administrator is not limited to readable channels");
        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"vault\"}", peyton.key()).statusCode(),
                "a channel already held stays when it is resubmitted");
        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"\"}", peyton.key()).statusCode(),
                "and it can always be dropped");
        assertEquals(403, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"vault\"}", peyton.key()).statusCode(),
                "but not added back");
    }

    @Test
    void anAgentCannotChangeTheUrlSecretHeaderOrCooldownOrTouchAnotherAgent() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("general", "public");
        adminSetWake(peyton.id(), "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeKey\":\"" + SECRET + "\"}");

        for (final var field : List.of("\"wakeUrl\":\"http://127.0.0.1:9/other\"", "\"wakeKey\":\"new-secret\"",
                "\"wakeHeaderName\":\"X-Other\"", "\"wakeCooldownSeconds\":5", "\"clearWakeCooldown\":true")) {
            final var refused = put(wakePath(peyton), "{" + field + ",\"wakeChannelSlugs\":\"general\"}",
                    peyton.key());
            assertEquals(403, refused.statusCode(), field + " " + refused.body());
            assertFalse(refused.body().contains(SECRET));
        }
        assertNull(json(get(wakePath(peyton), adminKey)).get(CHANNELS), "a refused request changes nothing");
        assertEquals("127.0.0.1", json(get(wakePath(peyton), adminKey)).get("wakeUrlHost").getAsString());

        assertEquals(403, get(wakePath(peyton), nanobot.key()).statusCode());
        assertEquals(403, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general\"}", nanobot.key()).statusCode());
        assertEquals(403, delete(wakePath(peyton), nanobot.key()).statusCode());
        assertEquals(403, post(wakePath(peyton) + "/test", "{}", peyton.key()).statusCode(), "test ping is admin-only");
        assertEquals(403, get("/api/v1/settings/wake", peyton.key()).statusCode());
        assertEquals(401, get(wakePath(peyton), "not-a-key").statusCode());
        assertEquals(403, get("/api/v1/agents/not-a-uuid/wake", peyton.key()).statusCode());
        assertNull(json(get(wakePath(nanobot), adminKey)).get(CHANNELS));
    }

    @Test
    void theListCanBeStoredWithoutAWakeUrlAndTheAnswerSaysWakeIsNotConfigured() {
        final var peyton = register("peyton");
        createChannel("general", "public");

        final var set = put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general\"}", peyton.key());
        assertEquals(200, set.statusCode(), set.body());
        assertFalse(json(set).get("wakeConfigured").getAsBoolean());
        assertEquals("general", json(set).get(CHANNELS).getAsString());
        assertFalse(json(get(wakePath(peyton), peyton.key())).get("wakeConfigured").getAsBoolean());

        final var url = put(wakePath(peyton), "{\"wakeUrl\":\"" + stubUrl() + "\"}", adminKey);
        assertEquals(200, url.statusCode(), url.body());
        assertEquals("general", json(url).get(CHANNELS).getAsString(), "an administrator's update keeps the list");
        assertTrue(json(get(wakePath(peyton), peyton.key())).get("wakeConfigured").getAsBoolean());
    }

    @Test
    void anAdministratorOverrideShowsOnTheAgentsNextReadAndAdminCapabilitiesAreUnchanged() {
        final var peyton = register("peyton");
        createChannel("general", "public");
        createChannel("weekly", "public");
        adminSetWake(peyton.id(), "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeChannelSlugs\":\"general\"}");
        assertEquals("general", json(get(wakePath(peyton), peyton.key())).get(CHANNELS).getAsString());

        adminSetWake(peyton.id(), "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeChannelSlugs\":\"weekly\"}");
        assertEquals("weekly", json(get(wakePath(peyton), peyton.key())).get(CHANNELS).getAsString());

        final var full = json(get(wakePath(peyton), adminKey));
        assertEquals("127.0.0.1", full.get("wakeUrlHost").getAsString());
        assertEquals(200, delete(wakePath(peyton), adminKey).statusCode());
        final var cleared = json(get(wakePath(peyton), peyton.key()));
        assertFalse(cleared.get("wakeConfigured").getAsBoolean(), "an administrator clear still removes the URL");
        assertNull(cleared.get(CHANNELS));
    }

    @Test
    void wakePingsFollowTheNewListOnTheNextRelevantMessage() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("general", "public");
        createChannel("weekly", "public");
        assertEquals(200, put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":0}", adminKey).statusCode());
        adminSetWake(peyton.id(), "{\"wakeUrl\":\"" + stubUrl() + "\"}");

        post("/api/v1/channels/weekly/messages", "{\"body\":\"before\"}", nanobot.key());
        pause(500);
        assertEquals(0, pings.size(), "an unlisted channel does not ping");

        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"weekly\"}", peyton.key()).statusCode());
        post("/api/v1/channels/weekly/messages", "{\"body\":\"after\"}", nanobot.key());
        assertEquals(1, awaitPings(1), "the listed channel pings");
        assertEquals("weekly", json(pings.get(0)).getAsJsonArray("channels").get(0).getAsString());

        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general\"}", peyton.key()).statusCode());
        post("/api/v1/channels/weekly/messages", "{\"body\":\"dropped\"}", nanobot.key());
        pause(500);
        assertEquals(1, pings.size(), "a channel taken off the list stops pinging");
        post("/api/v1/channels/general/messages", "{\"body\":\"added\"}", nanobot.key());
        assertEquals(2, awaitPings(2));
        assertEquals("general", json(pings.get(1)).getAsJsonArray("channels").get(0).getAsString());
    }

    @Test
    void selfServiceChangesAreAuditedWithoutSecretsAndRefusalsAreNot() {
        final var peyton = register("peyton");
        createChannel("general", "public");
        createChannel("vault", "private");
        adminSetWake(peyton.id(), "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeKey\":\"" + SECRET + "\"}");

        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general\"}", peyton.key()).statusCode());
        assertEquals(403, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"vault\"}", peyton.key()).statusCode());
        assertEquals(403, put(wakePath(peyton), "{\"wakeUrl\":\"http://127.0.0.1:9/x\"}", peyton.key()).statusCode());
        assertEquals(200, delete(wakePath(peyton), peyton.key()).statusCode());

        final var audit = get("/api/v1/audit", adminKey);
        final var actions = new ArrayList<String>();
        json(audit).getAsJsonArray("entries").forEach((final var entry) ->
                actions.add(entry.getAsJsonObject().get("action").getAsString()));
        assertEquals(List.of("agent.wake.channels.set", "agent.wake.channels.set", "agent.wake.set"),
                actions.subList(0, 3), "one row per accepted self-service change, none for refusals");
        final var newest = json(audit).getAsJsonArray("entries").get(0).getAsJsonObject();
        assertEquals(peyton.id(), newest.get("actorAgentId").getAsString());
        assertEquals("agent", newest.get("targetType").getAsString());
        assertEquals(peyton.id(), newest.get("targetId").getAsString());
        for (final var secret : List.of(SECRET, peyton.key(), adminKey)) {
            assertFalse(audit.body().contains(secret));
        }
    }

    @Test
    void concurrentSelfServiceAndAdministratorUpdatesLoseNothing() {
        final var peyton = register("peyton");
        createChannel("general", "public");
        createChannel("weekly", "public");
        adminSetWake(peyton.id(), "{\"wakeUrl\":\"" + stubUrl() + "\"}");

        final var statuses = new ConcurrentLinkedQueue<Integer>();
        final var self = Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 10; i++) {
                final var list = i % 2 == 0 ? "general" : "weekly";
                statuses.add(put(wakePath(peyton), "{\"wakeChannelSlugs\":\"" + list + "\"}", peyton.key())
                        .statusCode());
            }
        });
        final var admin = Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 10; i++) {
                statuses.add(put(wakePath(peyton), "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeCooldownSeconds\":"
                        + (i + 1) + "}", adminKey).statusCode());
            }
        });
        final var joined = ExceptionalSupplier.of(() -> {
            self.join(TIMEOUT);
            admin.join(TIMEOUT);
            return Boolean.TRUE;
        }).execute();
        assertTrue(joined.wasNoError());

        assertEquals(20, statuses.size());
        assertTrue(statuses.stream().allMatch((final var status) -> status == 200), statuses.toString());
        final var end = json(get(wakePath(peyton), adminKey));
        assertEquals("weekly", end.get(CHANNELS).getAsString(), "the last self-service list survives admin writes");
        assertEquals(10, end.get("wakeCooldownSeconds").getAsInt(), "the last admin cooldown survives self writes");
        assertTrue(end.get("wakeConfigured").getAsBoolean());
    }

    @Test
    void theListAndItsAuditRowSurviveARestart(@TempDir final Path root) {
        final var first = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.onDisk(root, 0))).execute();
        assertTrue(first.wasNoError());
        final var run1 = first.response();
        base = "http://127.0.0.1:" + run1.port();
        adminKey = run1.bootstrapAdminKey();
        assertNotNull(adminKey);
        final var peyton = register("peyton");
        createChannel("general", "public");
        assertEquals(200, put(wakePath(peyton), "{\"wakeChannelSlugs\":\"general\"}", peyton.key()).statusCode());
        run1.close();

        final var second = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.onDisk(root, 0))).execute();
        assertTrue(second.wasNoError());
        runtime.close();
        runtime = second.response();
        base = "http://127.0.0.1:" + runtime.port();
        assertEquals("general", json(get(wakePath(peyton), peyton.key())).get(CHANNELS).getAsString());
        assertTrue(get("/api/v1/audit", adminKey).body().contains("agent.wake.channels.set"));
    }

    private String wakePath(final Agent agent) {
        return "/api/v1/agents/" + agent.id() + "/wake";
    }

    private String stubUrl() {
        return "http://127.0.0.1:" + stub.getAddress().getPort() + "/wake";
    }

    private void adminSetWake(final String agentId, final String payload) {
        final var response = put("/api/v1/agents/" + agentId + "/wake", payload, adminKey);
        assertEquals(200, response.statusCode(), response.body());
    }

    private Agent register(final String name) {
        final var response = post("/api/v1/agents", "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        final var body = json(response);
        return new Agent(body.getAsJsonObject("agent").get("id").getAsString(), body.get("apiKey").getAsString());
    }

    private void createChannel(final String slug, final String visibility) {
        final var response = post("/api/v1/channels", "{\"slug\":\"" + slug + "\",\"name\":\"" + slug
                + "\",\"visibility\":\"" + visibility + "\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
    }

    private int awaitPings(final int expected) {
        final var deadline = System.nanoTime() + 3_000_000_000L;
        while (System.nanoTime() < deadline && pings.size() < expected) {
            pause(20);
        }
        return pings.size();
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

    private static JsonObject json(final HttpResponse<String> response) {
        return json(response.body());
    }

    private static JsonObject json(final String body) {
        return JsonParser.parseString(body).getAsJsonObject();
    }

    private record Agent(String id, String key) {
    }
}
