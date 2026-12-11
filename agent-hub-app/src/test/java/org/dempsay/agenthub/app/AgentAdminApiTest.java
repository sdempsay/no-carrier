package org.dempsay.agenthub.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.agenthub.app.config.AppConfig;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Suspend, revoke, and restore routes for agents, credential revocation, and the administrator inventory.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class AgentAdminApiTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String WAKE_SECRET = "wk-secret-not-in-inventory";

    private HubRuntime runtime;
    private HttpClient client;
    private String base;
    private String adminKey;
    private String adminId;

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
    void suspendRevokeAndReactivateStopAndRestoreAnAgentAtOnceAndAreAudited() {
        final var alice = register("alice");
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode());
        assertEquals(201, post("/api/v1/channels", "{\"slug\":\"general\",\"name\":\"General\"}", adminKey)
                .statusCode());
        final var posted = post("/api/v1/channels/general/messages", "{\"body\":\"hello\"}", alice.key());
        assertEquals(201, posted.statusCode());

        final var suspended = lifecycle(alice.id(), "suspended", adminKey);
        assertEquals(200, suspended.statusCode(), suspended.body());
        assertEquals("suspended", body(suspended).get("lifecycleState").getAsString());
        assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode(), "the very next request");

        assertEquals(200, lifecycle(alice.id(), "active", adminKey).statusCode());
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode());

        assertEquals(200, lifecycle(alice.id(), "revoked", adminKey).statusCode());
        assertEquals(401, post("/api/v1/channels/general/messages", "{\"body\":\"again\"}", alice.key())
                .statusCode());
        assertEquals(200, lifecycle(alice.id(), "active", adminKey).statusCode(), "revoked is undoable too");
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode());

        final var author = body(get("/api/v1/agents/" + alice.id(), adminKey));
        assertEquals("alice", author.get("name").getAsString(), "the agent record and its id are kept");
        final var messages = array(get("/api/v1/channels/general/messages", adminKey));
        assertEquals(alice.id(), messages.get(0).getAsJsonObject().get("authorAgentId").getAsString(),
                "history keeps its author");

        final var actions = auditActions();
        assertEquals(List.of("agent.reactivate", "agent.revoke", "agent.reactivate", "agent.suspend", "channel.create",
                "agent.create"), actions.subList(0, 6));
        final var newest = audit().get(0).getAsJsonObject();
        assertEquals(adminId, newest.get("actorAgentId").getAsString());
        assertEquals("agent", newest.get("targetType").getAsString());
        assertEquals(alice.id(), newest.get("targetId").getAsString());
        assertFalse(audit().toString().contains(alice.key()));
        assertFalse(audit().toString().contains(adminKey));
    }

    @Test
    void thereIsNoWayToDeleteAnAgent() {
        final var alice = register("alice");

        assertEquals(404, delete("/api/v1/agents/" + alice.id(), adminKey).statusCode());
        assertEquals(404, delete("/api/v1/agents/" + alice.id() + "/lifecycle", adminKey).statusCode());
        assertEquals(200, get("/api/v1/agents/" + alice.id(), adminKey).statusCode());
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode());
    }

    @Test
    void onlyAnAdministratorMayChangeLifecycleOrCredentialsOrReadTheInventory() {
        final var alice = register("alice");
        final var bob = register("bob");
        final var credentialId = credentialIdOf("bob");
        final var before = auditActions().size();

        assertEquals(403, lifecycle(bob.id(), "suspended", alice.key()).statusCode());
        assertEquals(403, lifecycle(alice.id(), "suspended", alice.key()).statusCode(), "not even its own");
        assertEquals(403, credential(bob.id(), credentialId, "revoked", alice.key()).statusCode());
        assertEquals(403, get("/api/v1/admin/agents", alice.key()).statusCode());
        assertEquals(401, lifecycle(bob.id(), "suspended", "not-a-key").statusCode());
        assertEquals(401, get("/api/v1/admin/agents", "not-a-key").statusCode());

        assertEquals(200, get("/api/v1/agents/me", bob.key()).statusCode(), "nothing changed");
        assertEquals(before, auditActions().size(), "refused calls are not audited");
    }

    @Test
    void refusedLifecycleChangesAreExplainedAndNotAudited() {
        final var alice = register("alice");
        final var before = auditActions().size();

        assertEquals(404, lifecycle("00000000-0000-0000-0000-000000000000", "suspended", adminKey).statusCode());
        assertEquals(404, lifecycle("not-a-uuid", "suspended", adminKey).statusCode());
        assertEquals(422, lifecycle(alice.id(), "deleted", adminKey).statusCode());
        assertEquals(422, lifecycle(alice.id(), "pending", adminKey).statusCode());
        assertEquals(422, put("/api/v1/agents/" + alice.id() + "/lifecycle", "{}", adminKey).statusCode());
        assertEquals(422, put("/api/v1/agents/" + alice.id() + "/lifecycle", "", adminKey).statusCode());
        final var same = lifecycle(alice.id(), "active", adminKey);
        assertEquals(409, same.statusCode());
        assertEquals("CONFLICT", body(same).get("code").getAsString());

        assertEquals(before, auditActions().size());
    }

    @Test
    void theLastActiveAdministratorAndItsLastCredentialAreProtected() {
        final var before = auditActions().size();
        final var adminCredential = credentialIdOf("admin");

        final var suspend = lifecycle(adminId, "suspended", adminKey);
        assertEquals(409, suspend.statusCode(), suspend.body());
        assertEquals(409, lifecycle(adminId, "revoked", adminKey).statusCode());
        assertEquals(409, credential(adminId, adminCredential, "revoked", adminKey).statusCode());
        assertEquals(200, get("/api/v1/agents/me", adminKey).statusCode());
        assertEquals(before, auditActions().size());

        final var second = register("Admin");
        assertEquals(200, lifecycle(adminId, "suspended", second.key()).statusCode(),
                "another administrator remains, so the first may go");
        assertEquals(409, lifecycle(second.id(), "revoked", second.key()).statusCode());
        assertEquals(401, get("/api/v1/agents/me", adminKey).statusCode());
        assertEquals(200, lifecycle(adminId, "active", second.key()).statusCode());
    }

    @Test
    void aRevokedCurrentCredentialIsRestoredAuditedAndWorksAgain() {
        final var alice = register("alice");
        final var credentialId = credentialIdOf("alice");

        final var revoked = credential(alice.id(), credentialId, "revoked", adminKey);
        assertEquals(200, revoked.statusCode(), revoked.body());
        assertEquals("revoked", body(revoked).get("state").getAsString());
        assertFalse(revoked.body().contains("keyHash"));
        assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode());
        assertEquals("active", agent("alice").get("status").getAsString(), "the agent itself is untouched");
        final var revokedEntry = agent("alice").getAsJsonArray("credentials").get(0).getAsJsonObject();
        assertEquals("revoked", revokedEntry.get("state").getAsString());
        assertTrue(revokedEntry.get("current").getAsBoolean(),
                "a plain-revoked credential stays the agent's current key");

        assertEquals(409, credential(alice.id(), credentialId, "revoked", adminKey).statusCode());
        final var before = auditActions().size();
        final var restore = credential(alice.id(), credentialId, "active", adminKey);
        assertEquals(200, restore.statusCode(), restore.body());
        assertEquals("active", body(restore).get("state").getAsString());
        assertFalse(restore.body().contains("keyHash"));
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode(), "the same key works again");
        assertEquals(before + 1, auditActions().size(), "a successful restore is audited");
        assertEquals(409, credential(alice.id(), credentialId, "active", adminKey).statusCode(),
                "restoring an active credential is a no-op conflict");
        assertEquals(before + 1, auditActions().size(), "the refused second restore is not audited");

        assertEquals(404, credential(alice.id(), "00000000-0000-0000-0000-000000000000", "revoked", adminKey)
                .statusCode());
        assertEquals(404, credential(adminId, credentialId, "revoked", adminKey).statusCode(),
                "a credential is addressed through its own agent");
        assertEquals(422, credential(alice.id(), credentialId, "deleted", adminKey).statusCode());
        assertEquals(422, put("/api/v1/agents/" + alice.id() + "/credentials/" + credentialId, "{}", adminKey)
                .statusCode());

        final var actions = auditActions();
        assertEquals("credential.restore", actions.get(0));
        assertEquals("credential.revoke", actions.get(1));
        final var newest = audit().get(0).getAsJsonObject();
        assertEquals("credential", newest.get("targetType").getAsString());
        assertEquals(credentialId, newest.get("targetId").getAsString());
        assertEquals(adminId, newest.get("actorAgentId").getAsString());
        assertFalse(audit().toString().contains(alice.key()), "the audit log never carries a key");
    }

    @Test
    void theInventoryListsEveryAgentWithStatusRolesCredentialsAndServerRecordedLastSeen() {
        final var alice = register("alice");
        final var bob = register("bob");
        assertEquals(200, put("/api/v1/agents/" + alice.id() + "/capabilities", "{\"capabilities\":[\"archive\"]}",
                adminKey).statusCode());
        assertEquals(200, put("/api/v1/agents/" + alice.id() + "/wake",
                "{\"wakeUrl\":\"http://127.0.0.1:9/wake\",\"wakeKey\":\"" + WAKE_SECRET + "\"}", adminKey)
                .statusCode());
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode());
        assertEquals(200, put("/api/v1/agents/" + alice.id() + "/status", "{\"declaredStatus\":\"away\"}",
                alice.key()).statusCode());
        assertEquals(200, lifecycle(bob.id(), "suspended", adminKey).statusCode());

        final var response = get("/api/v1/admin/agents", adminKey);
        assertEquals(200, response.statusCode(), response.body());
        final var agents = body(response, "agents");
        assertEquals(List.of("admin", "alice", "bob"), names(agents));

        final var aliceEntry = agent("alice");
        assertEquals(alice.id(), aliceEntry.get("id").getAsString());
        assertEquals("active", aliceEntry.get("status").getAsString());
        assertEquals(List.of("archive"), strings(aliceEntry.getAsJsonArray("roles")));
        assertEquals(1, aliceEntry.getAsJsonArray("credentials").size());
        assertEquals(credentialIdOf("alice"), aliceEntry.getAsJsonArray("credentials").get(0).getAsJsonObject()
                .get("id").getAsString());
        assertEquals("active", aliceEntry.getAsJsonArray("credentials").get(0).getAsJsonObject().get("state")
                .getAsString());
        assertTrue(aliceEntry.getAsJsonArray("credentials").get(0).getAsJsonObject().get("current")
                .getAsBoolean(), "the agent's only credential is its current one");
        assertTrue(aliceEntry.get("lastSeen").getAsString().endsWith("Z"));

        assertEquals(List.of("admin"), strings(agent("admin").getAsJsonArray("roles")));
        assertTrue(agent("admin").has("lastSeen"), "the administrator's own calls were seen");
        assertEquals("suspended", agent("bob").get("status").getAsString());
        assertFalse(agent("bob").has("lastSeen"), "bob never made a request");

        assertEquals("away", body(get("/api/v1/agents/" + alice.id(), adminKey)).get("declaredStatus")
                .getAsString(), "what an agent declares is its own and separate");
        assertFalse(body(get("/api/v1/agents/" + alice.id(), adminKey)).has("lastSeen"),
                "the public directory does not carry the server-recorded time");

        for (final var secret : List.of(alice.key(), bob.key(), adminKey, WAKE_SECRET, "keyHash", "pbkdf2",
                "127.0.0.1:9")) {
            assertFalse(response.body().contains(secret), "the inventory must not contain " + secret);
        }
    }

    @Test
    void aSuspendedAgentIsSeenNoMoreAndALaterRequestAfterReactivationIsSeenAgain() {
        final var alice = register("alice");
        assertEquals(200, get("/api/v1/agents/me", alice.key()).statusCode());
        final var seen = agent("alice").get("lastSeen").getAsString();

        assertEquals(200, lifecycle(alice.id(), "suspended", adminKey).statusCode());
        assertEquals(401, get("/api/v1/agents/me", alice.key()).statusCode());
        assertEquals(seen, agent("alice").get("lastSeen").getAsString(), "a refused request records nothing");
    }

    private JsonObject agent(final String name) {
        final var agents = body(get("/api/v1/admin/agents", adminKey), "agents");
        for (final var element : agents) {
            if (name.equals(element.getAsJsonObject().get("name").getAsString())) {
                return element.getAsJsonObject();
            }
        }
        return fail("no agent named " + name);
    }

    private String credentialIdOf(final String name) {
        return agent(name).getAsJsonArray("credentials").get(0).getAsJsonObject().get("id").getAsString();
    }

    private static List<String> names(final JsonArray agents) {
        final var names = new ArrayList<String>();
        agents.forEach((final var agent) -> names.add(agent.getAsJsonObject().get("name").getAsString()));
        return names;
    }

    private static List<String> strings(final JsonArray array) {
        final var values = new ArrayList<String>();
        array.forEach((final var value) -> values.add(value.getAsString()));
        return values;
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

    private HttpResponse<String> lifecycle(final String agentId, final String state, final String key) {
        return put("/api/v1/agents/" + agentId + "/lifecycle", "{\"lifecycleState\":\"" + state + "\"}", key);
    }

    private HttpResponse<String> credential(final String agentId, final String credentialId, final String state,
            final String key) {
        return put("/api/v1/agents/" + agentId + "/credentials/" + credentialId, "{\"state\":\"" + state + "\"}",
                key);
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

    private static JsonArray body(final HttpResponse<String> response, final String field) {
        return body(response).getAsJsonArray(field);
    }

    private static JsonArray array(final HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonArray();
    }

    private record Agent(String id, String key) {
    }
}
