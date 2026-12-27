package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.agenthub.app.http.ApiRoutes;
import org.dempsay.agenthub.app.http.HttpAdapter;
import org.dempsay.agenthub.core.port.AuditPage;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Credential rotation over HTTP: the administrator route, the self-service route, the audit row, and
 * the refusals.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class CredentialRotationApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
    private String adminId;

    @TempDir
    Path dataDir;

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
    }

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void anAdministratorRotatesACredentialAndTheOldKeyDiesAtOnce() {
        final var alice = register("alice");
        final var oldCredentialId = credentialIdOf("alice");
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode(), "warms the auth cache");

        final var rotated = rotate(alice.id(), oldCredentialId, "{}", adminKey);
        assertEquals(200, rotated.statusCode(), rotated.body());
        final var json = body(rotated);
        final var newKey = json.get("apiKey").getAsString();
        final var newCredentialId = json.get("credentialId").getAsString();
        assertNotEquals(alice.key(), newKey);
        assertNotEquals(oldCredentialId, newCredentialId);
        assertEquals(alice.id(), json.get("agentId").getAsString());
        assertEquals(oldCredentialId, json.get("oldCredentialId").getAsString());
        final var credential = json.getAsJsonObject("credential");
        assertEquals(newCredentialId, credential.get("id").getAsString());
        assertEquals(alice.id(), credential.get("agentId").getAsString());
        assertEquals("alice-key", credential.get("label").getAsString(), "the old label is kept");
        assertEquals("active", credential.get("state").getAsString());
        assertTrue(credential.get("createdAt").getAsString().endsWith("Z"));
        assertFalse(rotated.body().contains("keyHash"), "no hash in the answer");
        assertEquals(1, rotated.body().split(newKey, -1).length - 1, "the key is shown exactly once");

        assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode(),
                "the very next request with the old key, cache included");
        assertEquals(200, get("/api/v1/agents/me", newKey).statusCode());

        final var newest = audit().get(0).getAsJsonObject();
        assertEquals("credential.rotate", newest.get("action").getAsString());
        assertEquals(adminId, newest.get("actorAgentId").getAsString());
        assertEquals("credential.rotate", newest.get("targetType").getAsString());
        assertEquals(alice.id() + ":" + oldCredentialId + ":" + newCredentialId,
                newest.get("targetId").getAsString());
        final var auditText = audit().toString();
        assertFalse(auditText.contains(newKey), "the new key is nowhere in the audit log");
        assertFalse(auditText.contains(alice.key()), "the old key is nowhere in the audit log");
    }

    @Test
    void aRotatedAwayCredentialCannotBeRestoredAndExactlyOneKeyStaysActive() {
        final var alice = register("alice");
        final var oldCredentialId = credentialIdOf("alice");
        final var rotated = rotate(alice.id(), oldCredentialId, "{}", adminKey);
        assertEquals(200, rotated.statusCode(), rotated.body());
        final var newKey = body(rotated).get("apiKey").getAsString();
        assertTrue(body(rotated).getAsJsonObject("credential").get("current").getAsBoolean(),
                "the replacement is the current credential");
        assertEquals(200, get("/api/v1/agents/me", newKey).statusCode());

        final var before = auditActions().size();
        final var restore = put("/api/v1/agents/" + alice.id() + "/credentials/" + oldCredentialId,
                "{\"state\":\"active\"}", adminKey);
        assertEquals(409, restore.statusCode(), restore.body());
        assertEquals("CONFLICT", body(restore).get("code").getAsString());
        assertTrue(body(restore).get("message").getAsString().contains("cannot be restored"), restore.body());
        assertEquals(before, auditActions().size(), "a refused restore is not audited");

        assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode(),
                "the rotated-away key stays revoked");
        assertEquals(200, get("/api/v1/agents/me", newKey).statusCode(), "the replacement still works");
        final var agents = body(get("/api/v1/admin/agents", adminKey), "agents");
        JsonObject aliceEntry = null;
        for (final var element : agents) {
            final var entry = element.getAsJsonObject();
            if (alice.id().equals(entry.get("id").getAsString())) {
                aliceEntry = entry;
            }
        }
        assertNotNull(aliceEntry);
        final var states = new ArrayList<String>();
        final var currents = new ArrayList<Boolean>();
        aliceEntry.getAsJsonArray("credentials").forEach((final var cred) -> {
            states.add(cred.getAsJsonObject().get("state").getAsString());
            currents.add(cred.getAsJsonObject().get("current").getAsBoolean());
        });
        assertEquals(1, states.stream().filter("active"::equals).count(), "exactly one active credential");
        assertEquals(1, states.stream().filter("revoked"::equals).count(),
                "the rotated-away credential stays in the inventory as revoked");
        assertEquals(1, currents.stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential");
        final var newCredentialId = body(rotated).get("credentialId").getAsString();
        aliceEntry.getAsJsonArray("credentials").forEach((final var cred) -> {
            final var object = cred.getAsJsonObject();
            assertEquals(object.get("id").getAsString().equals(newCredentialId),
                    object.get("current").getAsBoolean(),
                    "only the replacement is current after rotation");
        });

        final var revokeNew = put("/api/v1/agents/" + alice.id() + "/credentials/" + newCredentialId,
                "{\"state\":\"revoked\"}", adminKey);
        assertEquals(200, revokeNew.statusCode(), revokeNew.body());
        assertEquals(401, get("/api/v1/agents/me", newKey).statusCode(), "the revoked current key stops working");
        assertEquals(409, put("/api/v1/agents/" + alice.id() + "/credentials/" + oldCredentialId,
                "{\"state\":\"active\"}", adminKey).statusCode(),
                "the rotated-away key stays unrestorable while the new current key is revoked");
        final var restoreNew = put("/api/v1/agents/" + alice.id() + "/credentials/" + newCredentialId,
                "{\"state\":\"active\"}", adminKey);
        assertEquals(200, restoreNew.statusCode(), restoreNew.body());
        assertEquals(200, get("/api/v1/agents/me", newKey).statusCode(), "the restored current key works again");
        assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode(), "the old key stays dead");
        assertEquals(409, put("/api/v1/agents/" + alice.id() + "/credentials/" + oldCredentialId,
                "{\"state\":\"active\"}", adminKey).statusCode(), "and stays unrestorable after the restore");
        assertTrue(auditActions().contains("credential.restore"), "the restore is audited");
        assertFalse(auditActions().toString().contains(newKey), "no key in the audit log");
    }

    @Test
    void aLabelMayBeGivenForTheReplacement() {
        final var alice = register("alice");
        final var rotated = rotate(alice.id(), credentialIdOf("alice"), "{\"label\":\"second-key\"}", adminKey);
        assertEquals(200, rotated.statusCode(), rotated.body());
        assertEquals("second-key",
                body(rotated).getAsJsonObject("credential").get("label").getAsString());
    }

    @Test
    void aMalformedBodyAndAnOverLongLabelAreValidationFailures() {
        final var alice = register("alice");
        final var credentialId = credentialIdOf("alice");
        final var before = auditActions().size();

        final var malformed = rotate(alice.id(), credentialId, "{not json", adminKey);
        assertEquals(422, malformed.statusCode(), malformed.body());
        assertEquals("VALIDATION_FAILED", body(malformed).get("code").getAsString());

        final var overLong = rotate(alice.id(), credentialId,
                "{\"label\":\"" + "x".repeat(101) + "\"}", adminKey);
        assertEquals(422, overLong.statusCode(), overLong.body());
        assertEquals("VALIDATION_FAILED", body(overLong).get("code").getAsString());

        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode(), "nothing changed");
        assertEquals(before, auditActions().size(), "refused calls are not audited");
    }

    @Test
    void theBootstrapAdministratorRotatesItsOwnKeyThroughTheSelfRoute() {
        final var rotated = post("/api/v1/agents/me/credentials/rotate", "{}", adminKey);
        assertEquals(200, rotated.statusCode(), rotated.body());
        final var json = body(rotated);
        final var newKey = json.get("apiKey").getAsString();
        assertNotEquals(adminKey, newKey);
        assertEquals(adminId, json.get("agentId").getAsString());

        assertEquals(401, get("/api/v1/agents/me", adminKey).statusCode(),
                "the old bootstrap key died with the rotation");
        assertEquals(200, get("/api/v1/agents/me", newKey).statusCode());

        final var entries = body(get("/api/v1/audit?limit=100", newKey), "entries");
        final var newest = entries.get(0).getAsJsonObject();
        assertEquals("credential.rotate", newest.get("action").getAsString());
        assertEquals(adminId, newest.get("actorAgentId").getAsString());
        assertFalse(entries.toString().contains(newKey), "the new key is nowhere in the audit log");
    }

    @Test
    void anAgentRotatesItsOwnCredentialWithTheSelfServiceRoute() {
        final var alice = register("alice");
        final var oldCredentialId = credentialIdOf("alice");

        final var rotated = post("/api/v1/agents/me/credentials/rotate", "{}", alice.key());
        assertEquals(200, rotated.statusCode(), rotated.body());
        final var json = body(rotated);
        final var newKey = json.get("apiKey").getAsString();
        assertEquals(oldCredentialId, json.get("oldCredentialId").getAsString());
        assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode());
        assertEquals(200, get("/api/v1/agents/me", newKey).statusCode());
        assertEquals(401, post("/api/v1/agents/me/credentials/rotate", "{}", alice.key()).statusCode(),
                "the dead key cannot rotate again");

        final var newest = audit().get(0).getAsJsonObject();
        assertEquals("credential.rotate", newest.get("action").getAsString());
        assertEquals(alice.id(), newest.get("actorAgentId").getAsString());
        assertEquals(oldCredentialId, newest.get("credentialId").getAsString(),
                "the credential that authenticated the rotation");
        assertEquals(alice.id() + ":" + oldCredentialId + ":" + json.get("credentialId").getAsString(),
                newest.get("targetId").getAsString());
        assertFalse(audit().toString().contains(newKey));
    }

    @Test
    void rotationStillReturnsTheNewKeyWhenItsAuditEntryCannotBeStored() throws Exception {
        final var alice = register("alice");
        final var oldCredentialId = credentialIdOf("alice");
        final var real = runtime.graph();
        final var failingGraph = new HubServiceGraph(real.agents(), real.credentials(), real.channels(),
                real.messages(), real.auth(), real.authorization(), real.notifications(), real.bootstrap(),
                real.wakeSettings(), real.readCursors(), real.archive(),
                new FailingRotationAudit(real.audit()), real.channelAccess(), real.lifecycle(),
                real.memberships(), real.pushSubscriptions());
        final var pinger = new WakePinger();
        final var http = new HttpAdapter(0, AppConfig.LOOPBACK);
        final var savedBase = base;
        final var handler = new CapturingLogHandler();
        final var rotationLogger = Logger.getLogger("org.dempsay.agenthub.app.http.CredentialRotationRoutes");
        rotationLogger.addHandler(handler);
        try {
            new ApiRoutes(http, failingGraph, AppConfig.DEFAULT_MAX_MESSAGE_SIZE, new ChannelWakeups(), pinger)
                    .register();
            http.start();
            base = "http://127.0.0.1:" + http.port();

            final var rotated = post("/api/v1/agents/me/credentials/rotate", "{}", alice.key());
            assertEquals(200, rotated.statusCode(), rotated.body());
            final var json = body(rotated);
            final var newKey = json.get("apiKey").getAsString();
            final var newCredentialId = json.get("credentialId").getAsString();
            assertNotEquals(alice.key(), newKey);
            assertNotEquals(oldCredentialId, newCredentialId);
            assertEquals(oldCredentialId, json.get("oldCredentialId").getAsString());
            assertEquals(1, rotated.body().split(newKey, -1).length - 1, "the key is shown exactly once");

            assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode());
            assertEquals(200, get("/api/v1/agents/me", newKey).statusCode());

            assertTrue(handler.records().stream().anyMatch((final var record) -> Level.WARNING.equals(record.getLevel())),
                    "the audit failure is logged as a warning");
            assertTrue(handler.records().stream().noneMatch((final var record) -> record.getMessage().contains(newKey)),
                    "the new key is nowhere in the logs");
            assertTrue(handler.records().stream().noneMatch((final var record) -> record.getMessage().contains(alice.key())),
                    "the old key is nowhere in the logs");
            assertFalse(auditActions().contains("credential.rotate"), "no audit row was stored");
            final var auditText = audit().toString();
            assertFalse(auditText.contains(newKey), "the new key is nowhere in the audit log");
            assertFalse(auditText.contains(alice.key()), "the old key is nowhere in the audit log");
        } finally {
            rotationLogger.removeHandler(handler);
            base = savedBase;
            pinger.close();
            http.close();
        }
    }

    @Test
    void onlyAnAdministratorMayRotateAnotherAgentsCredential() {
        final var alice = register("alice");
        final var bob = register("bob");
        final var bobCredential = credentialIdOf("bob");
        final var before = auditActions().size();

        assertEquals(403, rotate(bob.id(), bobCredential, "{}", alice.key()).statusCode());
        assertEquals(403, rotate(alice.id(), credentialIdOf("alice"), "{}", alice.key()).statusCode(),
                "not even its own through the administrator route");
        assertEquals(401, rotate(bob.id(), bobCredential, "{}", "not-a-key").statusCode());
        assertEquals(401, post("/api/v1/agents/me/credentials/rotate", "{}", "not-a-key").statusCode());

        assertEquals(200, get("/api/v1/agents/me", bob.key()).statusCode(), "nothing changed");
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode(), "nothing changed");
        assertEquals(before, auditActions().size(), "refused calls are not audited");
    }

    @Test
    void aCredentialAddressedThroughAnotherAgentIsNotFoundAndARevokedOneConflicts() {
        final var alice = register("alice");
        final var bob = register("bob");
        final var aliceCredential = credentialIdOf("alice");

        assertEquals(404, rotate(bob.id(), aliceCredential, "{}", adminKey).statusCode(),
                "a credential is addressed through its own agent");
        assertEquals(404, rotate(alice.id(), "00000000-0000-0000-0000-000000000000", "{}", adminKey).statusCode());
        assertEquals(404, rotate("not-a-uuid", aliceCredential, "{}", adminKey).statusCode());
        assertEquals(404, rotate(alice.id(), "not-a-uuid", "{}", adminKey).statusCode());
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode(), "nothing changed");

        assertEquals(200, put("/api/v1/agents/" + alice.id() + "/credentials/" + aliceCredential,
                "{\"state\":\"revoked\"}", adminKey).statusCode());
        final var before = auditActions().size();
        final var refused = rotate(alice.id(), aliceCredential, "{}", adminKey);
        assertEquals(409, refused.statusCode(), refused.body());
        assertEquals("CONFLICT", body(refused).get("code").getAsString());
        assertEquals(before, auditActions().size(), "refused calls are not audited");
        assertFalse(refused.body().contains("apiKey"));
    }

    @Test
    void concurrentRotationsOfOneCredentialYieldExactlyOneSuccess() throws Exception {
        final var alice = register("alice");
        final var credentialId = credentialIdOf("alice");
        final var attempts = 4;
        final var ready = new CountDownLatch(attempts);
        final var go = new CountDownLatch(1);
        final var pool = Executors.newFixedThreadPool(attempts);
        try {
            final var futures = new ArrayList<Future<HttpResponse<String>>>();
            for (var i = 0; i < attempts; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
                    return rotate(alice.id(), credentialId, "{}", adminKey);
                }));
            }
            assertTrue(ready.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            go.countDown();
            final var answers = new ArrayList<HttpResponse<String>>();
            for (final var future : futures) {
                answers.add(future.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            }
            final var successes = answers.stream().filter(answer -> answer.statusCode() == 200).toList();
            assertEquals(1, successes.size(), "exactly one rotation succeeds: " + answers.stream()
                    .map(HttpResponse::statusCode).toList());
            assertTrue(answers.stream().filter(answer -> answer.statusCode() != 200)
                    .allMatch(answer -> answer.statusCode() == 409), "the rest conflict");
            final var winnerKey = body(successes.get(0)).get("apiKey").getAsString();
            assertEquals(200, get("/api/v1/agents/me", winnerKey).statusCode());
            assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode());
            assertEquals(1, auditActions().stream().filter("credential.rotate"::equals).count(),
                    "one audit row for the one rotation");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rotationSurvivesARestart() {
        final var savedBase = base;
        final var savedAdminKey = adminKey;
        final var savedRuntime = runtime;
        final var first = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.onDisk(dataDir, 0))).execute();
        assertTrue(first.wasNoError());
        final var firstRuntime = first.response();
        var firstClosed = false;
        try {
            base = "http://127.0.0.1:" + firstRuntime.port();
            adminKey = firstRuntime.bootstrapAdminKey();
            assertNotNull(adminKey);
            final var alice = register("alice");
            final var rotated = rotate(alice.id(), credentialIdOf("alice"), "{}", adminKey);
            assertEquals(200, rotated.statusCode(), rotated.body());
            final var newKey = body(rotated).get("apiKey").getAsString();
            assertEquals(200, get("/api/v1/agents/me", newKey).statusCode());
            final var newCredentialId = body(rotated).get("credentialId").getAsString();
            firstRuntime.close();
            firstClosed = true;

            final var second = ExceptionalSupplier.of(() -> HubRuntime.start(AppConfig.onDisk(dataDir, 0)))
                    .execute();
            assertTrue(second.wasNoError());
            runtime = second.response();
            base = "http://127.0.0.1:" + runtime.port();
            assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode(),
                    "the old key stays dead after a restart");
            assertEquals(200, get("/api/v1/agents/me", newKey).statusCode(),
                    "the replacement key survives the restart");
            assertEquals(1, auditActions().stream().filter("credential.rotate"::equals).count());
            assertTrue(audit().toString().contains(newCredentialId),
                    "the rotation audit row survives the restart");
        } finally {
            if (!firstClosed) {
                firstRuntime.close();
            }
            if (runtime != savedRuntime) {
                runtime.close();
                runtime = savedRuntime;
            }
            base = savedBase;
            adminKey = savedAdminKey;
        }
    }

    private String credentialIdOf(final String name) {
        final var agents = body(get("/api/v1/admin/agents", adminKey), "agents");
        for (final var element : agents) {
            if (name.equals(element.getAsJsonObject().get("name").getAsString())) {
                return element.getAsJsonObject().getAsJsonArray("credentials").get(0).getAsJsonObject()
                        .get("id").getAsString();
            }
        }
        return null;
    }

    private JsonArray audit() {
        final var response = get("/api/v1/audit?limit=100", adminKey);
        assertEquals(200, response.statusCode(), response.body());
        return body(response, "entries");
    }

    private List<String> auditActions() {
        final var actions = new ArrayList<String>();
        audit().forEach((final var entry) -> actions.add(entry.getAsJsonObject().get("action").getAsString()));
        return actions;
    }

    private HttpResponse<String> rotate(final String agentId, final String credentialId, final String payload,
            final String key) {
        return post("/api/v1/agents/" + agentId + "/credentials/" + credentialId + "/rotate", payload, key);
    }

    private Agent register(final String name) {
        final var response = post("/api/v1/agents", "{\"name\":\"" + name + "\",\"kind\":\"automated\"}", adminKey);
        assertEquals(201, response.statusCode(), response.body());
        final var json = body(response);
        return new Agent(json.getAsJsonObject("agent").get("id").getAsString(), json.get("apiKey").getAsString());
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

    private static JsonArray body(final HttpResponse<String> response, final String field) {
        return body(response).getAsJsonArray(field);
    }

    private record Agent(String id, String key) {
    }

    private static final class FailingRotationAudit implements AuditPort {
        private final AuditPort delegate;

        FailingRotationAudit(final AuditPort delegate) {
            this.delegate = delegate;
        }

        @Override
        public ExceptionalResponse<Boolean> record(final AuthPrincipal actor, final String action,
                final String targetType, final String targetId) {
            return AuditPort.CREDENTIAL_ROTATE.equals(action) ? ExceptionalResponse.failure()
                    : delegate.record(actor, action, targetType, targetId);
        }

        @Override
        public ExceptionalResponse<AuditPage> list(final String before, final int limit) {
            return delegate.list(before, limit);
        }
    }

    private static final class CapturingLogHandler extends Handler {
        private final List<LogRecord> records = new ArrayList<>();

        @Override
        public void publish(final LogRecord record) {
            if (record != null) {
                records.add(record);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        List<LogRecord> records() {
            return records;
        }
    }
}
