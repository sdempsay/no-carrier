package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Thread tracking first slice: author-written headlines, explicit thread state, structured waiting-on
 * identity, and the catch-up listing.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ThreadStateApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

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
    }

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void createRootWithHeadlineStateAndWaitingOnRoundTrips() {
        final var alice = register("alice");
        createChannel("general", "public");
        final var created = post("/api/v1/channels/general/messages",
                "{\"body\":\"we need a decision\",\"headline\":\"Ship it?\",\"threadState\":\"waiting\","
                        + "\"waitingOn\":\"shawn\"}",
                alice.key());
        assertEquals(201, created.statusCode(), created.body());
        final var json = body(created);
        assertEquals("Ship it?", json.get("headline").getAsString());
        assertEquals("waiting", json.get("threadState").getAsString());
        assertEquals("shawn", json.get("waitingOn").getAsString());

        final var read = array(get("/api/v1/channels/general/messages", alice.key())).get(0).getAsJsonObject();
        assertEquals("Ship it?", read.get("headline").getAsString());
        assertEquals("waiting", read.get("threadState").getAsString());
        assertEquals("shawn", read.get("waitingOn").getAsString());

        final var threads = array(get("/api/v1/threads", alice.key()));
        assertEquals(1, threads.size());
        assertEquals("Ship it?", threads.get(0).getAsJsonObject().get("headline").getAsString());
    }

    @Test
    void rootWithoutHeadlineStillWorksAndReadsOpen() {
        final var alice = register("alice");
        createChannel("general", "public");
        final var created = post("/api/v1/channels/general/messages", "{\"body\":\"old client post\"}", alice.key());
        assertEquals(201, created.statusCode(), created.body());
        final var json = body(created);
        assertTrue(!json.has("headline") || json.get("headline").isJsonNull(), "headline stays absent");
        assertEquals("open", json.get("threadState").getAsString());
        assertTrue(!json.has("waitingOn") || json.get("waitingOn").isJsonNull());
    }

    @Test
    void headlineTooLongOrMultilineIsRejected() {
        final var alice = register("alice");
        createChannel("general", "public");
        final var longHeadline = "h".repeat(161);
        assertEquals(422, post("/api/v1/channels/general/messages",
                "{\"body\":\"x\",\"headline\":\"" + longHeadline + "\"}", alice.key()).statusCode());
        assertEquals(422, post("/api/v1/channels/general/messages",
                "{\"body\":\"x\",\"headline\":\"line one\\nline two\"}", alice.key()).statusCode());
        assertEquals(422, post("/api/v1/channels/general/messages",
                "{\"body\":\"x\",\"threadState\":\"stale\"}", alice.key()).statusCode());
        assertEquals(422, post("/api/v1/channels/general/messages",
                "{\"body\":\"x\",\"waitingOn\":\"" + "w".repeat(65) + "\"}", alice.key()).statusCode());
        assertEquals(0, array(get("/api/v1/channels/general/messages", alice.key())).size(),
                "refused posts store nothing");
    }

    @Test
    void replyWithThreadFieldsIsRejected() {
        final var alice = register("alice");
        createChannel("general", "public");
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"root\"}", alice.key()));
        assertEquals(422, post("/api/v1/channels/general/messages",
                "{\"body\":\"reply\",\"parentMessageId\":\"" + rootId + "\",\"headline\":\"Nope\"}", alice.key())
                .statusCode());
        assertEquals(422, post("/api/v1/channels/general/messages",
                "{\"body\":\"reply\",\"parentMessageId\":\"" + rootId + "\",\"threadState\":\"done\"}", alice.key())
                .statusCode());
        assertEquals(1, array(get("/api/v1/channels/general/messages", alice.key())).size());
    }

    @Test
    void threadStateUpdateHappyPath() {
        final var alice = register("alice");
        createChannel("general", "public");
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"root\"}", alice.key()));

        final var updated = put("/api/v1/messages/" + rootId + "/thread-state",
                "{\"threadState\":\"waiting\",\"waitingOn\":\"shawn\",\"headline\":\"Decide this\"}", alice.key());
        assertEquals(200, updated.statusCode(), updated.body());
        assertEquals("waiting", body(updated).get("threadState").getAsString());
        assertEquals("shawn", body(updated).get("waitingOn").getAsString());
        assertEquals("Decide this", body(updated).get("headline").getAsString());

        // Clearing works: blank waitingOn and headline drop to absent, blank state reads as open.
        final var cleared = put("/api/v1/messages/" + rootId + "/thread-state",
                "{\"threadState\":\"\",\"waitingOn\":\"\",\"headline\":\"\"}", alice.key());
        assertEquals(200, cleared.statusCode(), cleared.body());
        assertEquals("open", body(cleared).get("threadState").getAsString());
        assertTrue(!body(cleared).has("waitingOn") || body(cleared).get("waitingOn").isJsonNull());
        assertTrue(!body(cleared).has("headline") || body(cleared).get("headline").isJsonNull());

        // A no-op body leaves the stored root alone.
        assertEquals(200, put("/api/v1/messages/" + rootId + "/thread-state", "{}", alice.key()).statusCode());
    }

    @Test
    void threadStateUpdateRejectsBadValuesAndNonRoots() {
        final var alice = register("alice");
        createChannel("general", "public");
        final var rootId = id(post("/api/v1/channels/general/messages", "{\"body\":\"root\"}", alice.key()));
        final var replyId = id(post("/api/v1/channels/general/messages",
                "{\"body\":\"reply\",\"parentMessageId\":\"" + rootId + "\"}", alice.key()));

        assertEquals(422, put("/api/v1/messages/" + rootId + "/thread-state", "{\"threadState\":\"stale\"}",
                alice.key()).statusCode());
        assertEquals(422, put("/api/v1/messages/" + rootId + "/thread-state",
                "{\"headline\":\"a\\nb\"}", alice.key()).statusCode());
        assertEquals(409, put("/api/v1/messages/" + replyId + "/thread-state", "{\"threadState\":\"done\"}",
                alice.key()).statusCode(), "replies carry no thread state");
        assertEquals(404, put("/api/v1/messages/" + UUID.randomUUID() + "/thread-state",
                "{\"threadState\":\"done\"}", alice.key()).statusCode());
        assertEquals(404, put("/api/v1/messages/not-a-uuid/thread-state", "{\"threadState\":\"done\"}",
                alice.key()).statusCode());
        assertEquals(422, put("/api/v1/messages/" + rootId + "/thread-state", "", alice.key()).statusCode());

        // A tombstone is not a live thread root.
        assertEquals(200, post("/api/v1/messages/" + rootId + "/redact", "", adminKey).statusCode());
        assertEquals(409, put("/api/v1/messages/" + rootId + "/thread-state", "{\"threadState\":\"done\"}",
                alice.key()).statusCode());
    }

    @Test
    void privateChannelThreadsDoNotLeakThroughCatchUpOrUpdate() {
        final var bob = register("bob");
        createChannel("vault", "private");
        final var rootId = id(post("/api/v1/channels/vault/messages",
                "{\"body\":\"classified\",\"headline\":\"Secret plan\",\"threadState\":\"waiting\","
                        + "\"waitingOn\":\"shawn\"}",
                adminKey));

        assertEquals(0, array(get("/api/v1/threads", bob.key())).size(), "bob cannot read the vault");
        assertEquals(404, put("/api/v1/messages/" + rootId + "/thread-state", "{\"threadState\":\"done\"}",
                bob.key()).statusCode(), "the answer does not reveal that the message exists");
        assertEquals(401, get("/api/v1/threads", "not-a-key").statusCode());

        final var visible = array(get("/api/v1/threads", adminKey));
        assertEquals(1, visible.size());
        assertEquals("Secret plan", visible.get(0).getAsJsonObject().get("headline").getAsString());
        assertEquals(200, put("/api/v1/messages/" + rootId + "/thread-state", "{\"threadState\":\"done\"}",
                adminKey).statusCode());
    }

    @Test
    void catchUpLimitAppliesAfterReadableChannelFiltering() {
        final var bob = register("bob");
        createChannel("general", "public");
        createChannel("vault", "private");
        final var visibleId = id(post("/api/v1/channels/general/messages",
                "{\"body\":\"visible work\",\"headline\":\"Visible\"}", bob.key()));
        final var privateOne = id(post("/api/v1/channels/vault/messages",
                "{\"body\":\"secret one\",\"headline\":\"Secret one\"}", adminKey));
        final var privateTwo = id(post("/api/v1/channels/vault/messages",
                "{\"body\":\"secret two\",\"headline\":\"Secret two\"}", adminKey));
        // Touch the private roots so their updatedAt is strictly newer than the visible root.
        assertEquals(200, put("/api/v1/messages/" + privateOne + "/thread-state",
                "{\"headline\":\"Secret one touched\"}", adminKey).statusCode());
        assertEquals(200, put("/api/v1/messages/" + privateTwo + "/thread-state",
                "{\"headline\":\"Secret two touched\"}", adminKey).statusCode());

        final var threads = array(get("/api/v1/threads?limit=2", bob.key()));
        assertEquals(1, threads.size(), "private roots must not crowd out the visible thread");
        assertEquals(visibleId, threads.get(0).getAsJsonObject().get("id").getAsString());
    }

    @Test
    void waitingOnFilterIsCaseInsensitive() {
        final var alice = register("alice");
        createChannel("general", "public");
        id(post("/api/v1/channels/general/messages",
                "{\"body\":\"blocked thread\",\"headline\":\"Blocked\",\"threadState\":\"waiting\","
                        + "\"waitingOn\":\"shawn\"}",
                alice.key()));

        assertEquals(1, array(get("/api/v1/threads?waitingOn=shawn", alice.key())).size());
        assertEquals(1, array(get("/api/v1/threads?waitingOn=SHAWN", alice.key())).size(),
                "waitingOn matches case-insensitively");
        assertEquals(1, array(get("/api/v1/threads?waitingOn=Shawn", alice.key())).size());
        final var match = array(get("/api/v1/threads?waitingOn=SHAWN", alice.key()));
        assertEquals("shawn", match.get(0).getAsJsonObject().get("waitingOn").getAsString(),
                "stored waitingOn keeps its case");
        assertEquals(0, array(get("/api/v1/threads?waitingOn=dexter", alice.key())).size());
    }

    @Test
    void catchUpFiltersByStateAndWaitingOnAndExcludesNonRoots() {
        final var alice = register("alice");
        createChannel("general", "public");
        final var openId = id(post("/api/v1/channels/general/messages",
                "{\"body\":\"open thread\",\"headline\":\"Open work\"}", alice.key()));
        final var waitingId = id(post("/api/v1/channels/general/messages",
                "{\"body\":\"blocked thread\",\"headline\":\"Blocked\",\"threadState\":\"waiting\","
                        + "\"waitingOn\":\"dexter\"}",
                alice.key()));
        final var decidedId = id(post("/api/v1/channels/general/messages",
                "{\"body\":\"settled\",\"headline\":\"Settled\",\"threadState\":\"decided\"}", alice.key()));
        id(post("/api/v1/channels/general/messages",
                "{\"body\":\"a reply\",\"parentMessageId\":\"" + openId + "\"}", alice.key()));

        // Tombstones and archived roots stay out of catch-up.
        assertEquals(200, post("/api/v1/messages/" + decidedId + "/redact", "", adminKey).statusCode());
        assertEquals(200, put("/api/v1/agents/" + alice.id() + "/capabilities", "{\"capabilities\":[\"archive\"]}",
                adminKey).statusCode());
        assertEquals(200, post("/api/v1/channels/general/threads/archive",
                "{\"threadIds\":[\"" + openId + "\"],\"inactiveDays\":0}", alice.key()).statusCode());

        final var all = array(get("/api/v1/threads", alice.key()));
        assertEquals(1, all.size(), "only the live waiting root remains");
        assertEquals(waitingId, all.get(0).getAsJsonObject().get("id").getAsString());

        final var waiting = array(get("/api/v1/threads?state=waiting", alice.key()));
        assertEquals(1, waiting.size());
        assertEquals(0, array(get("/api/v1/threads?state=open", alice.key())).size());
        assertEquals(0, array(get("/api/v1/threads?state=done", alice.key())).size());

        assertEquals(1, array(get("/api/v1/threads?waitingOn=dexter", alice.key())).size());
        assertEquals(0, array(get("/api/v1/threads?waitingOn=nanobot", alice.key())).size());
        assertEquals(0, array(get("/api/v1/threads?state=waiting&waitingOn=nanobot", alice.key())).size());

        assertEquals(422, get("/api/v1/threads?state=stale", alice.key()).statusCode(),
                "unknown state is rejected");
        assertEquals(422, get("/api/v1/threads?limit=101", alice.key()).statusCode());
    }

    private void createChannel(final String slug, final String visibility) {
        assertEquals(201, post("/api/v1/channels",
                "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\",\"visibility\":\"" + visibility + "\"}",
                adminKey).statusCode());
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

    private record Agent(String id, String key) {
    }
}
