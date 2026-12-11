package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentCredentialDtoStore;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.AgentDtoStore;
import org.dempsay.agenthub.core.port.AgentInventoryEntry;
import org.dempsay.agenthub.core.service.AgentLifecycleService;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.BearerAuthService;
import org.dempsay.agenthub.core.service.CredentialServiceImpl;
import org.dempsay.agenthub.store.fs.FsAgentCredentialDtoStore;
import org.dempsay.agenthub.store.fs.FsAgentDtoStore;
import org.dempsay.agenthub.store.hash.Pbkdf2CredentialHasher;
import org.dempsay.agenthub.store.memory.MemoryAgentCredentialDtoStore;
import org.dempsay.agenthub.store.memory.MemoryAgentDtoStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Suspend, revoke, and restore of agents, credential revocation (a revoked credential cannot be restored),
 * the last-administrator guard, the inventory, and the server-recorded last seen time.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class AgentLifecycleTest {
    private static final Instant START = Instant.parse("2026-12-09T10:00:00Z");

    private MutableClock clock;
    private AgentDtoStore agentStore;
    private AgentCredentialDtoStore credentialStore;
    private AgentRegistryService agents;
    private CredentialServiceImpl credentials;
    private AgentLifecycleService lifecycle;
    private BearerAuthService auth;

    @BeforeEach
    void setUp() {
        bind(new MemoryAgentDtoStore(), new MemoryAgentCredentialDtoStore());
    }

    @Test
    void aSuspendedOrRevokedAgentFailsAuthenticationAtOnceAndReactivationRestoresIt() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        assertTrue(auth.authenticate("alice-key").wasNoError(), "warms the authentication cache");

        assertEquals("suspended", lifecycle.setAgentState(aliceId, "suspended").value().resource().lifecycleState());
        assertTrue(auth.authenticate("alice-key").wasError(), "a cached key must not outlive the suspension");

        assertTrue(lifecycle.setAgentState(aliceId, "active").succeeded());
        assertTrue(auth.authenticate("alice-key").wasNoError());

        assertEquals("revoked", lifecycle.setAgentState(aliceId, "revoked").value().resource().lifecycleState());
        assertTrue(auth.authenticate("alice-key").wasError());

        assertTrue(lifecycle.setAgentState(aliceId, "active").succeeded(), "revoked is undoable");
        assertTrue(auth.authenticate("alice-key").wasNoError());

        final var kept = agents.get(aliceId).response();
        assertEquals("alice", kept.resource().name(), "the agent record and its id are kept");
        assertEquals(List.of("active"), credentialStates(alice), "an agent change leaves its credentials alone");
    }

    @Test
    void refusesUnknownAgentsInvalidTargetsAndNoOps() {
        final var alice = UUID.fromString(newAgent("alice", "alice-key"));

        assertEquals("NOT_FOUND", lifecycle.setAgentState(UUID.randomUUID(), "suspended").code());
        assertEquals("VALIDATION", lifecycle.setAgentState(alice, "pending").code());
        assertEquals("VALIDATION", lifecycle.setAgentState(alice, "deleted").code());
        assertEquals("CONFLICT", lifecycle.setAgentState(alice, "active").code(), "already active");
        assertTrue(lifecycle.setAgentState(alice, "suspended").succeeded());
        assertEquals("CONFLICT", lifecycle.setAgentState(alice, "suspended").code(), "already suspended");
    }

    @Test
    void theLastActiveAdministratorCannotBeSuspendedOrRevoked() {
        final var first = UUID.fromString(newAgent("admin", "first-key"));

        assertEquals("CONFLICT", lifecycle.setAgentState(first, "suspended").code());
        assertEquals("CONFLICT", lifecycle.setAgentState(first, "revoked").code());
        assertEquals("active", agents.get(first).response().resource().lifecycleState());
        assertTrue(auth.authenticate("first-key").wasNoError());

        final var second = UUID.fromString(newAgent("Admin", "second-key"));
        assertTrue(lifecycle.setAgentState(first, "suspended").succeeded(), "another administrator remains");
        assertEquals("CONFLICT", lifecycle.setAgentState(second, "revoked").code(), "now the second is the last");
        assertTrue(lifecycle.setAgentState(first, "active").succeeded());
        assertTrue(lifecycle.setAgentState(second, "revoked").succeeded());
        assertEquals("CONFLICT", lifecycle.setAgentState(first, "suspended").code(), "and now the first is");
    }

    @Test
    void anAdministratorWithNoActiveCredentialDoesNotCountAsRemaining() {
        final var first = UUID.fromString(newAgent("admin", "first-key"));
        final var second = newAgent("admin", "second-key");
        assertTrue(lifecycle.setCredentialState(UUID.fromString(second),
                UUID.fromString(credentialIds(second).get(0)), "revoked").succeeded());

        assertEquals("CONFLICT", lifecycle.setAgentState(first, "suspended").code(),
                "the other administrator cannot authenticate");
    }

    @Test
    void anOrdinaryAgentIsNeverGuarded() {
        final var alice = UUID.fromString(newAgent("alice", "alice-key"));
        newAgent("admin", "admin-key");

        assertTrue(lifecycle.setAgentState(alice, "revoked").succeeded());
        assertTrue(lifecycle.setAgentState(alice, "suspended").succeeded());
    }

    @Test
    void aCredentialIsRevokedWithoutTouchingTheAgentAndCannotBeRestored() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var credentialId = UUID.fromString(credentialIds(alice).get(0));
        assertTrue(auth.authenticate("alice-key").wasNoError());

        final var revoked = lifecycle.setCredentialState(aliceId, credentialId, "revoked");
        assertEquals("revoked", revoked.value().resource().state());
        assertNotNull(revoked.value().resource().revokedAt());
        assertTrue(auth.authenticate("alice-key").wasError(), "a cached key must not outlive its revocation");
        assertEquals("active", agents.get(aliceId).response().resource().lifecycleState());

        final var restored = lifecycle.setCredentialState(aliceId, credentialId, "active");
        assertEquals("CONFLICT", restored.code());
        assertTrue(restored.message().contains("cannot be restored"), restored.message());
        assertTrue(auth.authenticate("alice-key").wasError(), "a revoked key never comes back");
        assertEquals(List.of("revoked"), credentialStates(alice));
    }

    @Test
    void aRotatedAwayCredentialCannotBeRestoredAndExactlyOneKeyStaysActive() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var oldCredential = UUID.fromString(credentialIds(alice).get(0));
        assertTrue(lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-new-key").succeeded());

        final var restored = lifecycle.setCredentialState(aliceId, oldCredential, "active");
        assertEquals("CONFLICT", restored.code());
        assertTrue(restored.message().contains("cannot be restored"), restored.message());
        assertTrue(auth.authenticate("alice-key").wasError(), "the rotated-away key stays dead");
        assertTrue(auth.authenticate("alice-new-key").wasNoError(), "the replacement stays the only live key");
        assertEquals(1, credentialStates(alice).stream().filter("active"::equals).count(),
                "exactly one active credential");
    }

    @Test
    void reactivatingAnAgentDoesNotRestoreACredentialRevokedOnItsOwn() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        assertTrue(lifecycle.setCredentialState(aliceId, UUID.fromString(credentialIds(alice).get(0)), "revoked")
                .succeeded());
        assertTrue(lifecycle.setAgentState(aliceId, "suspended").succeeded());
        assertTrue(lifecycle.setAgentState(aliceId, "active").succeeded());

        assertTrue(auth.authenticate("alice-key").wasError());
        assertEquals(List.of("revoked"), credentialStates(alice));
    }

    @Test
    void refusesCredentialChangesThatAreInvalidUnknownOrNoOps() {
        final var alice = newAgent("alice", "alice-key");
        final var bob = newAgent("bob", "bob-key");
        final var aliceId = UUID.fromString(alice);
        final var aliceCredential = UUID.fromString(credentialIds(alice).get(0));

        assertEquals("VALIDATION", lifecycle.setCredentialState(aliceId, aliceCredential, "expired").code());
        assertEquals("NOT_FOUND", lifecycle.setCredentialState(aliceId, UUID.randomUUID(), "revoked").code());
        assertEquals("NOT_FOUND", lifecycle.setCredentialState(UUID.fromString(bob), aliceCredential, "revoked")
                .code(), "a credential is addressed through its own agent");
        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, aliceCredential, "active").code(),
                "already active");
        assertTrue(lifecycle.setCredentialState(aliceId, aliceCredential, "revoked").succeeded());
        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, aliceCredential, "revoked").code());
        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, aliceCredential, "active").code(),
                "a revoked credential cannot be restored");
    }

    @Test
    void theLastActiveCredentialOfTheLastActiveAdministratorCannotBeRevoked() {
        final var admin = newAgent("admin", "admin-key");
        final var adminId = UUID.fromString(admin);
        final var first = UUID.fromString(credentialIds(admin).get(0));
        final var second = UUID.fromString(addCredential(adminId, "admin-key-2"));

        assertTrue(lifecycle.setCredentialState(adminId, first, "revoked").succeeded(), "another remains");
        assertEquals("CONFLICT", lifecycle.setCredentialState(adminId, second, "revoked").code());
        assertTrue(auth.authenticate("admin-key-2").wasNoError());

        assertEquals("CONFLICT", lifecycle.setCredentialState(adminId, first, "active").code(),
                "a revoked credential cannot be restored, so the first key stays revoked");
        assertEquals("CONFLICT", lifecycle.setCredentialState(adminId, second, "revoked").code(),
                "the remaining credential is still the last active administrator credential");
    }

    @Test
    void anotherActiveAdministratorLetsAnAdministratorCredentialGoButASuspendedOneDoesNot() {
        final var first = newAgent("admin", "first-key");
        final var second = newAgent("admin", "second-key");
        final var firstId = UUID.fromString(first);
        final var firstCredential = UUID.fromString(credentialIds(first).get(0));

        assertTrue(lifecycle.setAgentState(UUID.fromString(second), "suspended").succeeded());
        assertEquals("CONFLICT", lifecycle.setCredentialState(firstId, firstCredential, "revoked").code(),
                "a suspended administrator's credentials cannot take over");

        assertTrue(lifecycle.setAgentState(UUID.fromString(second), "active").succeeded());
        assertTrue(lifecycle.setCredentialState(firstId, firstCredential, "revoked").succeeded());
    }

    @Test
    void rotationReplacesTheKeyAndRevokesTheOldOneAtOnce() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var oldCredential = UUID.fromString(credentialIds(alice).get(0));
        assertTrue(auth.authenticate("alice-key").wasNoError(), "warms the authentication cache");

        final var rotated = lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-new-key");
        assertTrue(rotated.succeeded(), rotated.message());
        assertNotNull(rotated.value());
        final var replacement = rotated.value();
        assertEquals("active", replacement.resource().state());
        assertEquals("key-alice-key", replacement.resource().label(), "a null label keeps the old one");
        assertFalse(replacement.metadata().id().equals(oldCredential.toString()));

        assertTrue(auth.authenticate("alice-key").wasError(), "a cached key must not outlive its rotation");
        assertTrue(auth.authenticate("alice-new-key").wasNoError());
        assertEquals(List.of("active", "revoked"), credentialStates(alice).stream().sorted().toList());

        assertEquals("CONFLICT", lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-third-key").code(),
                "the old credential is already revoked");
        assertTrue(auth.authenticate("alice-new-key").wasNoError());

        final var relabelled = lifecycle.rotateCredential(aliceId, UUID.fromString(replacement.metadata().id()),
                "second-key", "alice-third-key");
        assertTrue(relabelled.succeeded(), relabelled.message());
        assertEquals("second-key", relabelled.value().resource().label());
        assertTrue(auth.authenticate("alice-new-key").wasError());
        assertTrue(auth.authenticate("alice-third-key").wasNoError());
    }

    @Test
    void rotationRefusesMismatchRevokedAndBlankKeys() {
        final var alice = newAgent("alice", "alice-key");
        final var bob = newAgent("bob", "bob-key");
        final var aliceId = UUID.fromString(alice);
        final var aliceCredential = UUID.fromString(credentialIds(alice).get(0));

        assertEquals("NOT_FOUND", lifecycle.rotateCredential(UUID.fromString(bob), aliceCredential, null, "x-key")
                .code(), "a credential is addressed through its own agent");
        assertEquals("NOT_FOUND", lifecycle.rotateCredential(aliceId, UUID.randomUUID(), null, "x-key").code());
        assertEquals("VALIDATION", lifecycle.rotateCredential(aliceId, aliceCredential, null, " ").code());
        assertEquals("VALIDATION",
                lifecycle.rotateCredential(aliceId, aliceCredential, "x".repeat(101), "x-key").code());
        assertTrue(auth.authenticate("alice-key").wasNoError(), "nothing changed");

        assertTrue(lifecycle.setCredentialState(aliceId, aliceCredential, "revoked").succeeded());
        assertEquals("CONFLICT", lifecycle.rotateCredential(aliceId, aliceCredential, null, "x-key").code(),
                "a revoked credential cannot be rotated");
        assertFalse(auth.authenticate("x-key").wasNoError());
    }

    @Test
    void aRotationSurvivesARestart(@TempDir final Path root) {
        bind(new FsAgentDtoStore(root), new FsAgentCredentialDtoStore(root));
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var oldCredential = UUID.fromString(credentialIds(alice).get(0));
        assertTrue(lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-new-key").succeeded());

        bind(new FsAgentDtoStore(root), new FsAgentCredentialDtoStore(root));

        assertTrue(auth.authenticate("alice-key").wasError(), "the old key stays dead");
        assertTrue(auth.authenticate("alice-new-key").wasNoError(), "the replacement survives");
        assertEquals(List.of("active", "revoked"), credentialStates(alice).stream().sorted().toList());
    }

    @Test
    void inventoryListsEveryAgentWithRolesCredentialStatesAndNoSecrets() {
        final var admin = newAgent("admin", "admin-key");
        final var bob = newAgent("Bob", "bob-key");
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var extra = addCredential(aliceId, "alice-key-2");
        assertTrue(agents.updateCapabilities(aliceId, "archive").wasNoError());
        assertTrue(lifecycle.setCredentialState(aliceId, UUID.fromString(extra), "revoked").succeeded());
        assertTrue(lifecycle.setAgentState(UUID.fromString(bob), "revoked").succeeded());
        assertTrue(lifecycle.setAgentState(aliceId, "suspended").succeeded());
        assertTrue(agents.updateWake(aliceId, "http://127.0.0.1:9/w", "wake-secret-value", null, null)
                .wasNoError());

        final var listed = lifecycle.inventory();
        assertTrue(listed.wasNoError());
        final var entries = listed.response();
        assertEquals(List.of("admin", "alice", "Bob"), entries.stream().map(AgentInventoryEntry::name).toList());

        final var adminEntry = entries.get(0);
        assertEquals(admin, adminEntry.id());
        assertEquals("active", adminEntry.status());
        assertEquals(List.of("admin"), adminEntry.roles());
        assertEquals(List.of(new AgentInventoryEntry.CredentialState(credentialIds(admin).get(0), "active")),
                adminEntry.credentials());
        assertNull(adminEntry.lastSeen(), "never authenticated");

        final var aliceEntry = entries.get(1);
        assertEquals("suspended", aliceEntry.status());
        assertEquals(List.of("archive"), aliceEntry.roles());
        assertEquals(List.of("active", "revoked"), aliceEntry.credentials().stream()
                .map(AgentInventoryEntry.CredentialState::state).sorted().toList());
        assertEquals(credentialIds(alice), aliceEntry.credentials().stream()
                .map(AgentInventoryEntry.CredentialState::id).toList());
        assertEquals("revoked", entries.get(2).status());
        assertEquals(List.of(), entries.get(2).roles());

        final var text = entries.toString();
        final var hashes = credentialStore.list((final var e) -> { }, AetherPrincipal.system()).response().stream()
                .map((final var row) -> row.resource().keyHash()).toList();
        assertEquals(4, hashes.size());
        hashes.forEach((final var hash) -> assertFalse(text.contains(hash), "no credential hash"));
        for (final var secret : List.of("admin-key", "bob-key", "alice-key", "wake-secret-value", "127.0.0.1")) {
            assertFalse(text.contains(secret), "no key, wake secret, or wake URL: " + secret);
        }
    }

    @Test
    void lastSeenIsRecordedByTheBoardAndWrittenAtMostOncePerMinute() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        assertNull(agents.get(aliceId).response().resource().lastSeen());

        assertTrue(auth.authenticate("alice-key").wasNoError());
        assertEquals(START.toString(), agents.get(aliceId).response().resource().lastSeen());
        final var version = agents.get(aliceId).response().metadata().version();

        clock.advance(Duration.ofSeconds(59));
        assertTrue(auth.authenticate("alice-key").wasNoError());
        assertEquals(START.toString(), agents.get(aliceId).response().resource().lastSeen(), "throttled");
        assertEquals(version, agents.get(aliceId).response().metadata().version(), "and not written");

        clock.advance(Duration.ofSeconds(2));
        assertTrue(auth.authenticate("alice-key").wasNoError());
        assertEquals(START.plusSeconds(61).toString(), agents.get(aliceId).response().resource().lastSeen());

        final var resource = agents.get(aliceId).response().resource();
        assertEquals("online", resource.declaredStatus(), "what the agent declares is untouched");
        assertNull(resource.lastSeenAt(), "so is the heartbeat time the agent reports");
        assertEquals("active", resource.lifecycleState());
    }

    @Test
    void statusAndHeartbeatLeaveLastSeenAlone() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        assertTrue(auth.authenticate("alice-key").wasNoError());

        assertTrue(agents.updateStatus(aliceId, "busy", "2020-01-01T00:00:00Z").wasNoError());
        final var resource = agents.get(aliceId).response().resource();
        assertEquals(START.toString(), resource.lastSeen());
        assertEquals("busy", resource.declaredStatus());
        assertEquals("2020-01-01T00:00:00Z", resource.lastSeenAt());
    }

    @Test
    void aRefusedKeyAndASuspendedAgentRecordNoLastSeen() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        assertTrue(lifecycle.setAgentState(aliceId, "suspended").succeeded());

        assertTrue(auth.authenticate("alice-key").wasError());
        assertTrue(auth.authenticate("wrong-key").wasError());
        assertNull(agents.get(aliceId).response().resource().lastSeen());
    }

    @Test
    void stateAndLastSeenSurviveARestart(@TempDir final Path root) {
        bind(new FsAgentDtoStore(root), new FsAgentCredentialDtoStore(root));
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var credentialId = UUID.fromString(credentialIds(alice).get(0));
        final var bob = newAgent("bob", "bob-key");
        assertTrue(auth.authenticate("alice-key").wasNoError());
        assertTrue(lifecycle.setAgentState(aliceId, "suspended").succeeded());
        assertTrue(lifecycle.setAgentState(UUID.fromString(bob), "revoked").succeeded());
        assertTrue(lifecycle.setAgentState(UUID.fromString(bob), "active").succeeded());
        assertTrue(lifecycle.setCredentialState(UUID.fromString(bob), UUID.fromString(credentialIds(bob).get(0)),
                "revoked").succeeded());

        bind(new FsAgentDtoStore(root), new FsAgentCredentialDtoStore(root));

        final var reloaded = agents.get(aliceId).response().resource();
        assertEquals("suspended", reloaded.lifecycleState());
        assertEquals(START.toString(), reloaded.lastSeen());
        assertTrue(auth.authenticate("alice-key").wasError());
        assertTrue(auth.authenticate("bob-key").wasError());
        assertEquals(List.of("revoked"), credentialStates(bob));
        assertTrue(lifecycle.setAgentState(aliceId, "active").succeeded());
        assertTrue(auth.authenticate("alice-key").wasNoError());
        assertEquals("active", credentials.get(credentialId).response().resource().state());
    }

    private void bind(final AgentDtoStore agentDocuments, final AgentCredentialDtoStore credentialDocuments) {
        clock = new MutableClock(START);
        agentStore = agentDocuments;
        credentialStore = credentialDocuments;
        final var hasher = new Pbkdf2CredentialHasher(1000);
        agents = new AgentRegistryService(agentStore);
        credentials = new CredentialServiceImpl(credentialStore, hasher);
        lifecycle = new AgentLifecycleService(agents, credentials);
        auth = new BearerAuthService(credentialStore, agentStore, hasher, clock);
    }

    private String newAgent(final String name, final String key) {
        final var created = agents.create(AgentDto.of(name, "automated", "online", "active")).response();
        addCredential(UUID.fromString(created.metadata().id()), key);
        return created.metadata().id();
    }

    private String addCredential(final UUID agentId, final String key) {
        final var created = credentials.create(agentId, new AgentCredentialDto(agentId.toString(), "unset",
                "key-" + key, null, null, null, "active"), key);
        assertTrue(created.wasNoError());
        return created.response().metadata().id();
    }

    private List<String> credentialIds(final String agentId) {
        return lifecycle.inventory().response().stream()
                .filter((final var entry) -> entry.id().equals(agentId))
                .findFirst().orElseThrow().credentials().stream()
                .map(AgentInventoryEntry.CredentialState::id).toList();
    }

    private List<String> credentialStates(final String agentId) {
        return lifecycle.inventory().response().stream()
                .filter((final var entry) -> entry.id().equals(agentId))
                .findFirst().orElseThrow().credentials().stream()
                .map(AgentInventoryEntry.CredentialState::state).toList();
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(final Instant start) {
            this.now = start;
        }

        void advance(final Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
