package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.agenthub.core.port.WakeCredentials;
import org.dempsay.utils.exceptional.api.ExceptionalResource;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wake pings against a local stub. The post path must return before the stub answers,
 * and the secret must not appear in any board response.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class WakePingTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String SECRET = "wk-secret-do-not-leak";

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
    private HttpServer stub;
    private final List<Hit> hits = new CopyOnWriteArrayList<>();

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
            server.createContext("/wake", exchange -> {
                final var handled = ExceptionalSupplier.of(() -> {
                    final var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    hits.add(new Hit(
                            exchange.getRequestMethod(),
                            body,
                            exchange.getRequestHeaders().getFirst("X-Agent-Hub-Wake-Key"),
                            exchange.getRequestHeaders().getFirst("X-Test-Wake"),
                            exchange.getRequestHeaders().getFirst("Authorization")));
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
    void homeChannelAndThreadRepliesPingAndIrrelevantMessagesDoNot() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("peyton");
        createChannel("general");
        setDelay(0);
        setWake(peyton.id(), stubUrl(), SECRET, null);

        postMessage("general", "nothing to see", nanobot.key(), null);
        pause(600);
        assertEquals(0, hits.size(), "a post outside the home channel and outside a thread they joined does not ping");

        final var homeId = postMessage("peyton", "hello peyton", nanobot.key(), null);
        assertEquals(1, awaitCount(1, 2_000));
        assertEquals("POST", hits.get(0).method());
        final var firstPayload = json(hits.get(0).body());
        assertEquals(1, firstPayload.getAsJsonArray("channels").size());
        assertEquals("peyton", firstPayload.getAsJsonArray("channels").get(0).getAsString());
        assertEquals(homeId, firstPayload.getAsJsonObject("newestMessageIds").get("peyton").getAsString());
        assertEquals("channel_activity", firstPayload.get("trigger").getAsString());
        assertEquals(1L, firstPayload.get("seq").getAsLong());
        assertFalse(hits.get(0).body().contains("hello peyton"));
        assertEquals(SECRET, hits.get(0).defaultHeader());

        final var root = postMessage("general", "peyton starts a thread", peyton.key(), null);
        pause(400);
        assertEquals(1, hits.size(), "the author is not pinged for their own message");

        final var replyId = postMessage("general", "reply in peyton's thread", nanobot.key(), root);
        assertEquals(2, awaitCount(2, 2_000), "a reply in a thread the agent started pings them");
        final var replyPayload = json(hits.get(1).body());
        assertEquals("thread_reply", replyPayload.get("trigger").getAsString());
        assertEquals(replyId, replyPayload.getAsJsonObject("newestMessageIds").get("general").getAsString());
        assertEquals(2L, replyPayload.get("seq").getAsLong());
        assertFalse(hits.get(1).body().contains("reply in peyton's thread"));

        final var otherRoot = postMessage("general", "someone else's topic", nanobot.key(), null);
        pause(400);
        assertEquals(2, hits.size(), "a reply target the agent has not touched does not ping");
        postMessage("general", "still not peyton's thread", nanobot.key(), otherRoot);
        pause(400);
        assertEquals(2, hits.size());

        postMessage("peyton", "peyton talking to themselves", peyton.key(), null);
        pause(400);
        assertEquals(2, hits.size(), "a home-channel post by the agent does not ping that agent");
    }

    @Test
    void extraSlugsWakeOnAPublicChannelAndLeaveHomeChannelMatchingInPlace() {
        final var nanobot = register("nanobot");
        final var peyton = register("peyton");
        createChannel("nanobot");
        createChannel("weekly-work");
        createChannel("engineering");
        setDelay(0);
        setWake(nanobot.id(), stubUrl(), SECRET, null, "weekly-work");

        postMessage("weekly-work", "top-level for nanobot", peyton.key(), null);
        assertEquals(1, awaitCount(1, 2_000), "an extra slug wakes on a top-level post");

        postMessage("engineering", "not listed", peyton.key(), null);
        pause(400);
        assertEquals(1, hits.size(), "a public channel that is not listed does not wake");

        postMessage("nanobot", "home still works", peyton.key(), null);
        assertEquals(2, awaitCount(2, 2_000), "the home channel still wakes when extras are set");

        final var view = get("/api/v1/agents/" + nanobot.id() + "/wake", adminKey);
        assertEquals(200, view.statusCode(), view.body());
        assertEquals("weekly-work", json(view).get("wakeChannelSlugs").getAsString());
        assertFalse(view.body().contains(SECRET), view.body());
    }

    @Test
    void aBurstProducesOnePingAndDelayZeroSendsWithoutWaiting() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("peyton");
        setWake(peyton.id(), stubUrl(), SECRET, null);

        final var defaults = get("/api/v1/settings/wake", adminKey);
        assertEquals(200, defaults.statusCode());
        assertEquals(30, json(defaults).get("wakeDelaySeconds").getAsInt());

        setDelay(2);
        final var started = System.nanoTime();
        for (int i = 0; i < 5; i++) {
            final var posted = post("/api/v1/channels/peyton/messages",
                    "{\"body\":\"burst " + i + "\"}", nanobot.key());
            assertEquals(201, posted.statusCode(), posted.body());
        }
        final var postingMillis = (System.nanoTime() - started) / 1_000_000L;
        assertTrue(postingMillis < 1_000, "scheduling the ping must not wait out the delay; took " + postingMillis + "ms");
        assertEquals(1, awaitCount(1, 3_000));
        pause(400);
        assertEquals(1, hits.size(), "messages inside the delay add no extra pings");

        hits.clear();
        setDelay(0);
        final var immediateStart = System.nanoTime();
        final var immediate = post("/api/v1/channels/peyton/messages", "{\"body\":\"now\"}", nanobot.key());
        final var immediateMillis = (System.nanoTime() - immediateStart) / 1_000_000L;
        assertEquals(201, immediate.statusCode());
        assertTrue(immediateMillis < 1_000, "delay 0 still returns the post before the ping; took " + immediateMillis + "ms");
        assertEquals(1, awaitCount(1, 2_000));
    }

    @Test
    void theSecretNeverAppearsInResponsesAndIsSentOnlyOnThePing() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("peyton");
        setDelay(0);
        final var bodies = new ArrayList<String>();

        final var logs = new CopyOnWriteArrayList<String>();
        final var handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                if (record.getMessage() != null) {
                    logs.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        handler.setLevel(Level.ALL);
        final var previous = WakePinger.LOG.getLevel();
        WakePinger.LOG.setLevel(Level.ALL);
        WakePinger.LOG.addHandler(handler);
        final var exercised = ExceptionalSupplier.of(() -> {
            bodies.add(setWake(peyton.id(), stubUrl(), SECRET, "X-Test-Wake").body());
            bodies.add(get("/api/v1/agents/" + peyton.id() + "/wake", adminKey).body());
            bodies.add(put("/api/v1/agents/" + peyton.id() + "/wake",
                    "{\"wakeUrl\":\"" + stubUrl() + "\"}", adminKey).body());
            bodies.add(get("/api/v1/agents", adminKey).body());
            bodies.add(get("/api/v1/agents/" + peyton.id(), adminKey).body());
            bodies.add(get("/api/v1/agents/me", peyton.key()).body());
            bodies.add(put("/api/v1/agents/" + peyton.id() + "/status",
                    "{\"declaredStatus\":\"busy\"}", peyton.key()).body());
            bodies.add(post("/api/v1/channels/peyton/messages", "{\"body\":\"visible\"}", nanobot.key()).body());
            assertEquals(1, awaitCount(1, 2_000));
            bodies.add(post("/api/v1/agents/" + peyton.id() + "/wake/test", "{}", adminKey).body());
            bodies.add(get("/api/v1/settings/wake", adminKey).body());
            return Boolean.TRUE;
        }).always(() -> {
            WakePinger.LOG.removeHandler(handler);
            WakePinger.LOG.setLevel(previous);
        }).execute();
        assertTrue(exercised.wasNoError());

        for (final var body : bodies) {
            assertFalse(body.contains(SECRET), body);
            assertFalse(body.contains("wakeKey"), body);
        }
        for (final var line : logs) {
            assertFalse(line.contains(SECRET), line);
        }
        assertEquals(SECRET, hits.get(0).customHeader(), "the ping itself carries the secret, in the configured header");
        assertFalse(hits.get(0).body().contains("visible"), "message content must never appear in wake body");
        assertTrue(json(hits.get(0).body()).has("seq"));
        assertEquals("{\"test\":true}", hits.get(1).body(), "admin test wake is marked as a test ping");
        final var view = json(bodies.get(0));
        assertTrue(view.get("wakeConfigured").getAsBoolean());
        assertEquals("127.0.0.1", view.get("wakeUrlHost").getAsString());
        assertEquals("X-Test-Wake", view.get("wakeHeaderName").getAsString());
        final var tested = json(bodies.get(bodies.size() - 2));
        assertEquals(204, tested.get("statusCode").getAsInt());
    }

    @Test
    void aBearerPrefixedSecretIsAcceptedAndSentOnThePing() {
        final var peyton = register("peyton");
        final var bearerSecret = "Bearer " + SECRET;
        setWake(peyton.id(), stubUrl(), bearerSecret, "Authorization");
        final var tested = post("/api/v1/agents/" + peyton.id() + "/wake/test", "{}", adminKey);
        assertEquals(200, tested.statusCode(), tested.body());
        assertEquals(204, json(tested).get("statusCode").getAsInt(), tested.body());
        assertEquals(1, awaitCount(1, 2_000));
        assertEquals(bearerSecret, hits.get(0).authorization());
        assertFalse(tested.body().contains(SECRET), tested.body());
        assertFalse(tested.body().contains("wakeKey"), tested.body());
    }

    @Test
    void anUnreachableWakeUrlDoesNotFailOrBlockThePost() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("peyton");
        setDelay(0);
        final var opened = ExceptionalResource.<ServerSocket, Integer>of(
                () -> new ServerSocket(0), ServerSocket::getLocalPort).execute();
        assertTrue(opened.wasNoError());
        final int closedPort = opened.response().intValue();
        setWake(peyton.id(), "http://127.0.0.1:" + closedPort + "/wake", SECRET, null);

        final var started = System.nanoTime();
        final var posted = post("/api/v1/channels/peyton/messages", "{\"body\":\"still stored\"}", nanobot.key());
        final var elapsed = (System.nanoTime() - started) / 1_000_000L;
        assertEquals(201, posted.statusCode(), posted.body());
        assertTrue(elapsed < 1_000, "the post must not wait on the wake call; took " + elapsed + "ms");
        assertFalse(posted.body().contains(SECRET));

        final var health = get("/health", null);
        assertEquals(200, health.statusCode());
        final var messages = get("/api/v1/channels/peyton/messages", nanobot.key());
        assertEquals(200, messages.statusCode());
        assertTrue(messages.body().contains("still stored"));
    }

    @Test
    void onlyAnAdministratorCanChangeWakeSettings() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        final var body = "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeKey\":\"" + SECRET + "\"}";
        // An agent may read and clear only its own extra wake channels (SelfWakeChannelsApiTest); another
        // agent's settings, and any URL or secret change even on its own, stay administrator-only.
        for (final var call : List.of(
                put("/api/v1/agents/" + peyton.id() + "/wake", body, peyton.key()),
                put("/api/v1/agents/" + peyton.id() + "/wake", body, nanobot.key()),
                get("/api/v1/agents/" + peyton.id() + "/wake", nanobot.key()),
                delete("/api/v1/agents/" + peyton.id() + "/wake", nanobot.key()),
                post("/api/v1/agents/" + peyton.id() + "/wake/test", "{}", peyton.key()),
                get("/api/v1/settings/wake", peyton.key()),
                put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":0}", peyton.key()))) {
            assertEquals(403, call.statusCode(), call.body());
            assertEquals("FORBIDDEN", json(call).get("code").getAsString());
            assertFalse(call.body().contains(SECRET), call.body());
        }

        final var ftp = put("/api/v1/agents/" + peyton.id() + "/wake",
                "{\"wakeUrl\":\"ftp://example/wake\",\"wakeKey\":\"" + SECRET + "\"}", adminKey);
        assertEquals(422, ftp.statusCode());
        assertFalse(ftp.body().contains(SECRET));

        final var tooHigh = put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":301}", adminKey);
        assertEquals(422, tooHigh.statusCode());
        final var negative = put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":-1}", adminKey);
        assertEquals(422, negative.statusCode());

        setWake(peyton.id(), stubUrl(), SECRET, null);
        final var cleared = delete("/api/v1/agents/" + peyton.id() + "/wake", adminKey);
        assertEquals(200, cleared.statusCode());
        assertFalse(json(cleared).get("wakeConfigured").getAsBoolean());
        assertFalse(cleared.body().contains(SECRET));
    }

    @Test
    void redactStripsTheSecretAndTheUrl() {
        final var text = WakePinger.redact(
                new IOException("POST wk-secret-do-not-leak failed for http://127.0.0.1:9/wake"),
                new WakeCredentials("http://127.0.0.1:9/wake", "X-Agent-Hub-Wake-Key", SECRET));
        assertFalse(text.contains(SECRET));
        assertFalse(text.contains("http://127.0.0.1:9/wake"));
        assertTrue(text.contains("[redacted]"));
        assertTrue(text.contains("[url]"));
    }

    @Test
    void burstAcrossChannelsMergesUnionOfChannelsIdsHighestTriggerAndSeq() {
        final var dexter = register("dexter");
        final var nanobot = register("nanobot");
        createChannel("dexter");
        createChannel("heed");
        createChannel("no-carrier");
        setDelay(2);
        setWake(dexter.id(), stubUrl(), SECRET, null, "heed");

        final var root = postMessage("no-carrier", "dexter starts a thread", dexter.key(), null);
        pause(100);
        assertEquals(0, hits.size());

        // 7-message burst across channels: channel_activity -> thread_reply -> @mention.
        postMessage("dexter", "home ping 1", nanobot.key(), null);
        postMessage("heed", "heed ping 1", nanobot.key(), null);
        final var latestHeed = postMessage("heed", "heed ping 2", nanobot.key(), null);
        postMessage("no-carrier", "reply 1", nanobot.key(), root);
        final var latestNoCarrier = postMessage("no-carrier", "hey @dexter please look", nanobot.key(), root);
        final var latestHome = postMessage("dexter", "home ping 2", nanobot.key(), null);

        assertEquals(1, awaitCount(1, 3_500), "burst inside debounce window merges into one wake");
        pause(400);
        assertEquals(1, hits.size());

        final var payload = json(hits.get(0).body());
        final var channels = payload.getAsJsonArray("channels");
        assertEquals(3, channels.size(), payload.toString());
        final var newest = payload.getAsJsonObject("newestMessageIds");
        assertEquals(latestHome, newest.get("dexter").getAsString());
        assertEquals(latestHeed, newest.get("heed").getAsString());
        assertEquals(latestNoCarrier, newest.get("no-carrier").getAsString());
        assertEquals("mention", payload.get("trigger").getAsString());
        assertEquals(1L, payload.get("seq").getAsLong());
        assertFalse(hits.get(0).body().contains("hey @dexter"));
    }

    @Test
    void perAgentCooldownOverridesBoardDelayWithoutSlowingOtherAgents() {
        final var fast = register("fast");
        final var slow = register("slow");
        final var sender = register("sender");
        createChannel("fast");
        createChannel("slow");
        setDelay(0);
        setWake(fast.id(), stubUrl(), SECRET, null, null);
        setWakeWithCooldown(slow.id(), stubUrl(), SECRET, 2);

        postMessage("fast", "ping fast", sender.key(), null);
        postMessage("slow", "ping slow", sender.key(), null);

        assertEquals(1, awaitCount(1, 1_000), "fast agent wakes immediately on board default 0");
        assertEquals("fast", json(hits.get(0).body()).getAsJsonArray("channels").get(0).getAsString());
        assertEquals(2, awaitCount(2, 3_500), "slow agent wakes after its 2s per-agent cooldown");
        assertEquals("slow", json(hits.get(1).body()).getAsJsonArray("channels").get(0).getAsString());

        final var invalid = put("/api/v1/agents/" + slow.id() + "/wake",
                "{\"wakeUrl\":\"" + stubUrl() + "\",\"wakeCooldownSeconds\":3601}", adminKey);
        assertEquals(422, invalid.statusCode());

        final var clearedCooldown = put("/api/v1/agents/" + slow.id() + "/wake",
                "{\"wakeUrl\":\"" + stubUrl() + "\",\"clearWakeCooldown\":true}", adminKey);
        assertEquals(200, clearedCooldown.statusCode(), clearedCooldown.body());
        assertFalse(json(clearedCooldown).has("wakeCooldownSeconds"));
    }

    @Test
    void activeLongPollSuppressesWakeOnThatChannelAndFailsOpenWhenClosed() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("peyton");
        createChannel("weekly-work");
        setDelay(0);
        setWake(peyton.id(), stubUrl(), SECRET, null, "weekly-work");

        final var longPollDone = new CountDownLatch(1);
        final var longPollBody = new String[1];
        final var waiter = Thread.ofVirtual().start(() -> {
            final var response = get("/api/v1/channels/peyton/messages?wait=10", peyton.key());
            longPollBody[0] = response.body();
            longPollDone.countDown();
        });
        pause(200);

        postMessage("peyton", "seen over long poll", nanobot.key(), null);
        final var waited = ExceptionalSupplier.of(() -> Boolean.valueOf(longPollDone.await(3, TimeUnit.SECONDS)))
                .execute();
        assertTrue(waited.wasNoError() && Boolean.TRUE.equals(waited.response()));
        assertTrue(longPollBody[0].contains("seen over long poll"));
        pause(300);
        assertEquals(0, hits.size(), "active long-poll on #peyton suppresses redundant wake ping");

        // Another channel where peyton is NOT long-polling still wakes immediately.
        postMessage("weekly-work", "other channel", nanobot.key(), null);
        assertEquals(1, awaitCount(1, 2_000));
        assertEquals("weekly-work", json(hits.get(0).body()).getAsJsonArray("channels").get(0).getAsString());

        // Once the long-poll is closed, subsequent messages in #peyton wake again (fail-open).
        final var joined = ExceptionalSupplier.of(() -> {
            waiter.join(2_000);
            return Boolean.TRUE;
        }).execute();
        assertTrue(joined.wasNoError());
        postMessage("peyton", "after long poll closed", nanobot.key(), null);
        assertEquals(2, awaitCount(2, 2_000));
        assertEquals("peyton", json(hits.get(1).body()).getAsJsonArray("channels").get(0).getAsString());
    }

    @Test
    void wakeSeqIsMonotonicAcrossRestartAndClearAndTestWakeDoesNotConsumeSeq(@TempDir final Path root) {
        final var run1 = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.onDisk(root, 0))).execute();
        assertTrue(run1.wasNoError());
        final var first = run1.response();
        final var savedBase = base;
        final var savedAdmin = adminKey;
        final String peytonId;
        final String nanobotKey;
        try {
            base = "http://127.0.0.1:" + first.port();
            adminKey = first.bootstrapAdminKey();
            final var peyton = register("peyton");
            final var nanobot = register("nanobot");
            peytonId = peyton.id();
            nanobotKey = nanobot.key();
            createChannel("peyton");
            setDelay(0);
            setWake(peytonId, stubUrl(), SECRET, null);

            postMessage("peyton", "msg 1", nanobotKey, null);
            assertEquals(1, awaitCount(1, 2_000));
            assertEquals(1L, json(hits.get(0).body()).get("seq").getAsLong());

            // Admin test wake sends {"test":true} and does not consume seq.
            final var tested = post("/api/v1/agents/" + peytonId + "/wake/test", "{}", adminKey);
            assertEquals(200, tested.statusCode());
            assertEquals(2, awaitCount(2, 2_000));
            assertEquals("{\"test\":true}", hits.get(1).body());

            // Clear and re-set wake URL: seq must still continue from 2.
            assertEquals(200, delete("/api/v1/agents/" + peytonId + "/wake", adminKey).statusCode());
            setWake(peytonId, stubUrl(), SECRET, null);
        } finally {
            first.close();
        }

        final var run2 = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.onDisk(root, 0))).execute();
        assertTrue(run2.wasNoError());
        final var second = run2.response();
        try {
            base = "http://127.0.0.1:" + second.port();
            hits.clear();
            postMessage("peyton", "msg 2 after restart", nanobotKey, null);
            assertEquals(1, awaitCount(1, 2_000));
            assertEquals(2L, json(hits.get(0).body()).get("seq").getAsLong(),
                    "seq must persist across restart and clear without resetting");
        } finally {
            second.close();
            base = savedBase;
            adminKey = savedAdmin;
        }
    }

    private void setWakeWithCooldown(final String agentId, final String url, final String secret, final int cooldown) {
        final var response = put("/api/v1/agents/" + agentId + "/wake",
                "{\"wakeUrl\":\"" + url + "\",\"wakeKey\":\"" + secret
                        + "\",\"wakeCooldownSeconds\":" + cooldown + "}",
                adminKey);
        assertEquals(200, response.statusCode(), response.body());
    }

    @Test
    void privateChannelDoesNotWakeNonAdminEvenOnHomeSlugAndDeleteCancelsPendingWake() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        final var createdPrivate = post("/api/v1/channels",
                "{\"slug\":\"peyton\",\"name\":\"Private Peyton\",\"visibility\":\"private\"}", adminKey);
        assertEquals(201, createdPrivate.statusCode(), createdPrivate.body());
        createChannel("weekly-work");
        setDelay(0);
        setWake(peyton.id(), stubUrl(), SECRET, null, "weekly-work");

        // Admin posts in private channel whose slug matches peyton's name: must NOT wake non-admin peyton.
        postMessage("peyton", "private admin note", adminKey, null);
        pause(400);
        assertEquals(0, hits.size(), "private channel activity must never wake non-admin agents");

        // Schedule a delayed wake, clear wake via DELETE, and re-set: pre-clear wake must be cancelled.
        setDelay(2);
        postMessage("weekly-work", "before clear", nanobot.key(), null);
        assertEquals(200, delete("/api/v1/agents/" + peyton.id() + "/wake", adminKey).statusCode());
        setWake(peyton.id(), stubUrl(), SECRET, null, "weekly-work");
        pause(2_400);
        assertEquals(0, hits.size(), "DELETE /wake must cancel any pending debounced wake");
    }

    @Test
    void aPendingWakeIsDroppedForChannelsOrAgentsThatLostAccessBeforeItFires() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("weekly-work");
        createChannel("other-work");
        setDelay(1);
        setWake(peyton.id(), stubUrl(), SECRET, null, "weekly-work,other-work");

        postMessage("weekly-work", "soon deleted", nanobot.key(), null);
        postMessage("other-work", "still open", nanobot.key(), null);
        final var doomed = runtime.graph().channels().getBySlug("weekly-work").response().metadata().id();
        assertTrue(runtime.graph().channels().delete(UUID.fromString(doomed), peyton.id(), "2026-12-09T00:00:00Z")
                .wasNoError());
        assertEquals(1, awaitCount(1, 3_000));
        final var payload = json(hits.get(0).body());
        assertEquals(1, payload.getAsJsonArray("channels").size(), "the deleted channel is dropped from the wake");
        assertEquals("other-work", payload.getAsJsonArray("channels").get(0).getAsString());
        assertFalse(payload.getAsJsonObject("newestMessageIds").has("weekly-work"));

        postMessage("other-work", "agent about to be suspended", nanobot.key(), null);
        assertTrue(runtime.graph().agents().updateLifecycle(UUID.fromString(peyton.id()), "suspended").wasNoError());
        pause(1_800);
        assertEquals(1, hits.size(), "a suspended agent gets no wake that was already pending");
    }

    @Test
    void anAgentSuspendedOrRevokedThroughTheAdminRouteGetsNoWakeUntilReactivated() {
        final var peyton = register("peyton");
        final var nanobot = register("nanobot");
        createChannel("peyton");
        setDelay(0);
        setWake(peyton.id(), stubUrl(), SECRET, null);
        final var route = "/api/v1/agents/" + peyton.id() + "/lifecycle";

        assertEquals(200, put(route, "{\"lifecycleState\":\"suspended\"}", adminKey).statusCode());
        postMessage("peyton", "while suspended", nanobot.key(), null);
        pause(600);
        assertEquals(0, hits.size(), "a suspended agent is not woken");

        assertEquals(200, put(route, "{\"lifecycleState\":\"revoked\"}", adminKey).statusCode());
        postMessage("peyton", "while revoked", nanobot.key(), null);
        pause(600);
        assertEquals(0, hits.size(), "a revoked agent is not woken");

        assertEquals(200, put(route, "{\"lifecycleState\":\"active\"}", adminKey).statusCode());
        postMessage("peyton", "after reactivation", nanobot.key(), null);
        assertEquals(1, awaitCount(1, 2_000), "reactivation restores wakes");
    }

    @Test
    void extraWakeChannelsAreStoredByChannelIdWhileSlugsStayTheEdgeFormat() {
        final var peyton = register("peyton");
        createChannel("weekly-work");
        final var response = setWake(peyton.id(), stubUrl(), SECRET, null, "Weekly-Work, not-yet-created");

        assertEquals("weekly-work,not-yet-created", json(response).get("wakeChannelSlugs").getAsString());
        final var stored = runtime.graph().agents().get(UUID.fromString(peyton.id())).response().resource();
        assertEquals(runtime.graph().channels().getBySlug("weekly-work").response().metadata().id(),
                stored.wakeChannelIds());
        assertEquals("weekly-work,not-yet-created", stored.wakeChannelSlugs(), "the full slug list is kept for rollback");
    }

    private String stubUrl() {
        return "http://127.0.0.1:" + stub.getAddress().getPort() + "/wake";
    }

    private void setDelay(final int seconds) {
        final var response = put("/api/v1/settings/wake", "{\"wakeDelaySeconds\":" + seconds + "}", adminKey);
        assertEquals(200, response.statusCode(), response.body());
    }

    private HttpResponse<String> setWake(final String agentId, final String url, final String secret,
            final String header) {
        return setWake(agentId, url, secret, header, null);
    }

    private HttpResponse<String> setWake(final String agentId, final String url, final String secret,
            final String header, final String channelSlugs) {
        final var payload = new StringBuilder("{\"wakeUrl\":\"").append(url).append("\"");
        if (secret != null) {
            payload.append(",\"wakeKey\":\"").append(secret).append("\"");
        }
        if (header != null) {
            payload.append(",\"wakeHeaderName\":\"").append(header).append("\"");
        }
        if (channelSlugs != null) {
            payload.append(",\"wakeChannelSlugs\":\"").append(channelSlugs).append("\"");
        }
        payload.append("}");
        final var response = put("/api/v1/agents/" + agentId + "/wake", payload.toString(), adminKey);
        assertEquals(200, response.statusCode(), response.body());
        return response;
    }

    private String postMessage(final String channel, final String body, final String key, final String parent) {
        final var payload = parent == null
                ? "{\"body\":\"" + body + "\"}"
                : "{\"body\":\"" + body + "\",\"parentMessageId\":\"" + parent + "\"}";
        final var response = post("/api/v1/channels/" + channel + "/messages", payload, key);
        assertEquals(201, response.statusCode(), response.body());
        return json(response).get("id").getAsString();
    }

    private Agent register(final String name) {
        final var response = post("/api/v1/agents", "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        final var body = json(response);
        return new Agent(body.getAsJsonObject("agent").get("id").getAsString(), body.get("apiKey").getAsString());
    }

    private void createChannel(final String slug) {
        final var response = post("/api/v1/channels", "{\"slug\":\"" + slug + "\",\"name\":\"" + slug + "\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
    }

    private int awaitCount(final int expected, final long timeoutMs) {
        final var deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (hits.size() >= expected) {
                return hits.size();
            }
            pause(20);
        }
        return hits.size();
    }

    private void pause(final long millis) {
        final var slept = ExceptionalSupplier.of(() -> {
            Thread.sleep(millis);
            return Boolean.TRUE;
        }).execute();
        assertTrue(slept.wasNoError());
    }

    private HttpResponse<String> get(final String path, final String key) {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).GET().timeout(TIMEOUT);
        if (key != null) {
            builder.header("Authorization", "Bearer " + key);
        }
        final var response = ExceptionalSupplier.of(() ->
                client.send(builder.build(), HttpResponse.BodyHandlers.ofString())).execute();
        assertTrue(response.wasNoError());
        return response.response();
    }

    private HttpResponse<String> post(final String path, final String body, final String key) {
        return send("POST", path, body, key);
    }

    private HttpResponse<String> put(final String path, final String body, final String key) {
        return send("PUT", path, body, key);
    }

    private HttpResponse<String> delete(final String path, final String key) {
        return send("DELETE", path, null, key);
    }

    private HttpResponse<String> send(final String method, final String path, final String body, final String key) {
        final var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + key);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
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

    private record Hit(String method, String body, String defaultHeader, String customHeader, String authorization) {
    }
}
