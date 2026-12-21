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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherAck;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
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
import org.dempsay.utils.exceptional.api.ExceptionalListener;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Suspend, revoke, and restore of agents, credential revocation (the current credential can be restored
 * after a plain revoke; a rotated-away one cannot), the last-administrator guard, the inventory, and the
 * server-recorded last seen time.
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
    private FailingCredentialStore failingCredentials;
    private Handler capturedLogHandler;

    @BeforeEach
    void setUp() {
        bind(new MemoryAgentDtoStore(), new MemoryAgentCredentialDtoStore());
    }

    @AfterEach
    void tearDown() {
        if (capturedLogHandler != null) {
            Logger.getLogger(CredentialServiceImpl.class.getName()).removeHandler(capturedLogHandler);
            capturedLogHandler = null;
        }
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
    void aRevokedCurrentCredentialCanBeRestoredAndWorksAgain() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var credentialId = UUID.fromString(credentialIds(alice).get(0));
        assertTrue(auth.authenticate("alice-key").wasNoError());

        final var revoked = lifecycle.setCredentialState(aliceId, credentialId, "revoked");
        assertEquals("revoked", revoked.value().resource().state());
        assertNotNull(revoked.value().resource().revokedAt());
        assertTrue(revoked.value().resource().isCurrent(), "a plain revoke keeps the key current");
        assertTrue(auth.authenticate("alice-key").wasError(), "a cached key must not outlive its revocation");
        assertEquals("active", agents.get(aliceId).response().resource().lifecycleState());

        final var restored = lifecycle.setCredentialState(aliceId, credentialId, "active");
        assertTrue(restored.succeeded(), restored.message());
        assertEquals("active", restored.value().resource().state());
        assertNull(restored.value().resource().revokedAt());
        assertTrue(restored.value().resource().isCurrent());
        assertTrue(auth.authenticate("alice-key").wasNoError(), "the same key works again after restore");
        assertEquals(List.of("active"), credentialStates(alice));
        assertEquals(List.of(true), credentialCurrents(alice), "exactly one current credential");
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
        assertFalse(credentials.get(oldCredential).response().resource().isCurrent(),
                "the old key is non-current after rotation");
        assertEquals(1, credentialCurrents(alice).stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential after rotation");
    }

    @Test
    void rotatingThenRevokingTheNewCurrentKeyRestoresOnlyTheNewKey() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var oldCredential = UUID.fromString(credentialIds(alice).get(0));
        final var rotated = lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-new-key");
        assertTrue(rotated.succeeded(), rotated.message());
        final var newCredential = UUID.fromString(rotated.value().metadata().id());

        assertTrue(lifecycle.setCredentialState(aliceId, newCredential, "revoked").succeeded());
        assertEquals(0, credentialStates(alice).stream().filter("active"::equals).count(), "no live key");
        assertTrue(credentials.get(newCredential).response().resource().isCurrent(),
                "the new key stays current after a plain revoke");
        assertEquals(1, credentialCurrents(alice).stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential");

        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, oldCredential, "active").code(),
                "the rotated-away key stays unrestorable");
        assertTrue(lifecycle.setCredentialState(aliceId, newCredential, "active").succeeded(),
                "the revoked current key can be restored");
        assertTrue(auth.authenticate("alice-new-key").wasNoError());
        assertTrue(auth.authenticate("alice-key").wasError(), "the old key stays dead");
        assertEquals(1, credentialStates(alice).stream().filter("active"::equals).count(),
                "exactly one active credential");
        assertTrue(credentials.get(newCredential).response().resource().isCurrent());
        assertFalse(credentials.get(oldCredential).response().resource().isCurrent());
        assertEquals(1, credentialCurrents(alice).stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential");
    }

    @Test
    void anExpiredCurrentCredentialCannotBeRestored() {
        final var created = agents.create(AgentDto.of("alice", "automated", "online", "active")).response();
        final var aliceId = UUID.fromString(created.metadata().id());
        final var expiredId = UUID.fromString(seedCredential(created.metadata().id(), "expired-key",
                "expired", Boolean.TRUE, null));

        final var restored = lifecycle.setCredentialState(aliceId, expiredId, "active");
        assertEquals("CONFLICT", restored.code());
        assertTrue(restored.message().contains("cannot be restored"), restored.message());
        assertTrue(credentials.restore(expiredId).wasError(), "the credential port refuses the same restore");
        assertEquals("expired", credentials.get(expiredId).response().resource().state());
        assertTrue(auth.authenticate("expired-key").wasError());
    }

    @Test
    void restoringTheCurrentKeyIsRefusedWhileAnotherKeyIsActive() {
        final var created = agents.create(AgentDto.of("alice", "automated", "online", "active")).response();
        final var alice = created.metadata().id();
        final var aliceId = UUID.fromString(alice);
        final var revokedId = UUID.fromString(seedCredential(alice, "revoked-key", "revoked", Boolean.TRUE,
                "2026-01-01T00:00:00Z"));
        final var activeId = UUID.fromString(seedCredential(alice, "active-key", "active", Boolean.FALSE, null));
        assertTrue(auth.authenticate("active-key").wasNoError(), "legacy data can hold a second live key");

        final var refused = lifecycle.setCredentialState(aliceId, revokedId, "active");
        assertEquals("CONFLICT", refused.code());
        assertTrue(refused.message().contains("Another credential is active"), refused.message());
        assertTrue(credentials.restore(revokedId).wasError(), "the credential port refuses it too");
        assertEquals("revoked", credentials.get(revokedId).response().resource().state());
        assertTrue(auth.authenticate("revoked-key").wasError());
        assertTrue(auth.authenticate("active-key").wasNoError());

        assertTrue(lifecycle.setCredentialState(aliceId, activeId, "revoked").succeeded(),
                "revoking the other live key clears the way");
        assertTrue(lifecycle.setCredentialState(aliceId, revokedId, "active").succeeded(),
                "the current key restores once no other key is active");
        assertTrue(auth.authenticate("revoked-key").wasNoError());
        assertTrue(auth.authenticate("active-key").wasError());
    }

    @Test
    void aFailedRevokeOfTheOldKeyInRotationWithdrawsTheReplacement() {
        failingCredentials = new FailingCredentialStore(new MemoryAgentCredentialDtoStore());
        bind(new MemoryAgentDtoStore(), failingCredentials);
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var oldCredential = UUID.fromString(credentialIds(alice).get(0));
        assertTrue(auth.authenticate("alice-key").wasNoError());

        failingCredentials.refuseUpdatesFor(oldCredential.toString());
        final var failed = lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-new-key");
        assertEquals("INTERNAL", failed.code(), failed.message());

        final var oldNow = credentials.get(oldCredential).response().resource();
        assertEquals("active", oldNow.state(), "the old key stays live when its revoke fails");
        assertTrue(oldNow.isCurrent(), "the old key stays current");
        final var replacementId = credentials.list().response().stream()
                .filter((final var row) -> alice.equals(row.resource().agentId())
                        && !oldCredential.toString().equals(row.metadata().id()))
                .findFirst().orElseThrow().metadata().id();
        final var replacement = credentials.get(UUID.fromString(replacementId)).response().resource();
        assertEquals("revoked", replacement.state(), "the replacement is withdrawn");
        assertFalse(replacement.isCurrent());
        assertNotNull(replacement.revokedAt());
        assertTrue(auth.authenticate("alice-key").wasNoError(), "the old key still works");
        assertTrue(auth.authenticate("alice-new-key").wasError(), "the withdrawn replacement never works");
        assertEquals(1, credentialCurrents(alice).stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential");
        assertEquals(1, credentialStates(alice).stream().filter("active"::equals).count(),
                "exactly one active credential");

        failingCredentials.clearRefusedUpdates();
        assertTrue(lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-third-key").succeeded(),
                "the store is not wedged: a retry rotates cleanly");
        assertTrue(auth.authenticate("alice-third-key").wasNoError());
        assertTrue(auth.authenticate("alice-key").wasError());
    }


    @Test
    void aFailedCompensatingWithdrawalIsLoggedAndMigrationRepairsIt() {
        failingCredentials = new FailingCredentialStore(new MemoryAgentCredentialDtoStore());
        bind(new MemoryAgentDtoStore(), failingCredentials);
        final var capturingHandler = new CapturingLogHandler();
        capturedLogHandler = capturingHandler;
        Logger.getLogger(CredentialServiceImpl.class.getName()).addHandler(capturingHandler);
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        final var oldCredential = UUID.fromString(credentialIds(alice).get(0));

        failingCredentials.refuseAllUpdates();
        final var failed = lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-new-key");
        assertEquals("INTERNAL", failed.code(), failed.message());
        final var records = new ArrayList<>(capturingHandler.records());
        assertTrue(records.stream().anyMatch((final var record) -> record.getLevel() == Level.SEVERE
                        && record.getMessage().contains("compensating withdrawal")
                        && record.getMessage().contains(oldCredential.toString())),
                "an unrecovered compensation failure is logged at SEVERE: " + records.stream()
                        .map(LogRecord::getMessage).toList());

        failingCredentials.clearRefusedUpdates();
        assertTrue(credentials.migrateCurrentKeys().wasNoError(),
                "migration is the explicit recovery path");
        assertEquals(1, credentialCurrents(alice).stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential after repair");
        assertEquals(1, credentialStates(alice).stream().filter("active"::equals).count(),
                "exactly one active credential after repair");
        assertTrue(auth.authenticate("alice-new-key").wasNoError(),
                "the latest issued credential is the surviving current key");
        assertTrue(auth.authenticate("alice-key").wasError(), "the older key is retired by migration");
    }

    @Test
    void rotatingAnActiveButNonCurrentCredentialIsRefused() {
        final var created = agents.create(AgentDto.of("alice", "automated", "online", "active")).response();
        final var alice = created.metadata().id();
        final var aliceId = UUID.fromString(alice);
        final var legacyId = UUID.fromString(seedCredential(alice, "legacy-key", "active", Boolean.FALSE, null));
        final var currentId = UUID.fromString(seedCredential(alice, "current-key", "active", Boolean.TRUE, null));

        assertEquals("CONFLICT", lifecycle.rotateCredential(aliceId, legacyId, null, "alice-new-key").code(),
                "an active non-current credential cannot be rotated");
        assertTrue(credentials.rotate(legacyId, new AgentCredentialDto(alice, "unset", "key-legacy-key",
                null, null, null, "active", Boolean.TRUE), "alice-new-key").wasError(),
                "the credential port enforces the same rule");
        assertTrue(auth.authenticate("alice-new-key").wasError(), "nothing was minted");
        assertTrue(lifecycle.rotateCredential(aliceId, currentId, null, "alice-new-key").succeeded(),
                "the current credential still rotates");
        assertTrue(auth.authenticate("alice-new-key").wasNoError());
    }

    @Test
    void migrationRetiresOlderActiveLegacyCredentials() {
        final var created = agents.create(AgentDto.of("alice", "automated", "online", "active")).response();
        final var alice = created.metadata().id();
        final var olderId = UUID.fromString(seedCredential(alice, "older-key", "active", null, null));
        final var latestId = UUID.fromString(seedCredential(alice, "latest-key", "active", null, null));
        assertTrue(auth.authenticate("older-key").wasNoError(), "legacy data lets both keys authenticate");
        assertTrue(auth.authenticate("latest-key").wasNoError());

        assertTrue(credentials.migrateCurrentKeys().wasNoError());
        assertEquals(0, credentials.migrateCurrentKeys().response().intValue(), "the migration is idempotent");
        assertTrue(credentials.get(latestId).response().resource().isCurrent());
        assertFalse(credentials.get(olderId).response().resource().isCurrent());
        assertEquals("revoked", credentials.get(olderId).response().resource().state(),
                "the older active credential is retired");
        assertNotNull(credentials.get(olderId).response().resource().revokedAt());
        assertTrue(auth.authenticate("latest-key").wasNoError());
        assertTrue(auth.authenticate("older-key").wasError(), "only one legacy key survives migration");
    }

    @Test
    void rotationStillSucceedsWhenSupersedingAStaleCurrentKeyFails() {
        failingCredentials = new FailingCredentialStore(new MemoryAgentCredentialDtoStore());
        bind(new MemoryAgentDtoStore(), failingCredentials);
        final var capturingHandler = new CapturingLogHandler();
        capturedLogHandler = capturingHandler;
        Logger.getLogger(CredentialServiceImpl.class.getName()).addHandler(capturingHandler);
        final var created = agents.create(AgentDto.of("alice", "automated", "online", "active")).response();
        final var alice = created.metadata().id();
        final var aliceId = UUID.fromString(alice);
        final var oldId = UUID.fromString(seedCredential(alice, "alice-key", "active", Boolean.TRUE, null));
        final var staleId = UUID.fromString(seedCredential(alice, "stale-key", "revoked", Boolean.TRUE,
                "2026-01-01T00:00:00Z"));

        failingCredentials.refuseUpdatesFor(staleId.toString());
        final var rotated = credentials.rotate(oldId, new AgentCredentialDto(alice, "unset", "key-alice-key",
                null, null, null, "active", Boolean.TRUE), "alice-new-key");
        assertTrue(rotated.wasNoError(),
                "a stale-current supersede failure is logged, not fatal to the rotation");
        final var replacementId = UUID.fromString(rotated.response().metadata().id());
        assertTrue(credentials.get(replacementId).response().resource().isCurrent());
        assertFalse(credentials.get(oldId).response().resource().isCurrent());
        assertEquals("revoked", credentials.get(oldId).response().resource().state());
        assertTrue(credentials.get(staleId).response().resource().isCurrent(),
                "the failed supersede leaves the stale flag for the next migration to repair");

        final var refused = lifecycle.setCredentialState(aliceId, staleId, "active");
        assertEquals("CONFLICT", refused.code(),
                "the another-active check still refuses restoring the stale key");
        assertTrue(auth.authenticate("alice-new-key").wasNoError());
        assertTrue(auth.authenticate("stale-key").wasError());

        failingCredentials.refuseLists();
        final var rotatedAgain = credentials.rotate(replacementId,
                new AgentCredentialDto(alice, "unset", "key-alice-new-key", null, null, null, "active",
                        Boolean.TRUE), "alice-third-key");
        failingCredentials.clearRefusedLists();
        assertTrue(rotatedAgain.wasNoError(),
                "a stale-current supersede listing failure is logged, not fatal to the rotation");
        final var secondReplacementId = UUID.fromString(rotatedAgain.response().metadata().id());
        assertTrue(credentials.get(secondReplacementId).response().resource().isCurrent());
        assertFalse(credentials.get(replacementId).response().resource().isCurrent());
        assertEquals("revoked", credentials.get(replacementId).response().resource().state());
        assertTrue(credentials.get(staleId).response().resource().isCurrent(),
                "the failed supersede listing leaves the stale flag for the next migration to repair");
        assertTrue(auth.authenticate("alice-third-key").wasNoError());
        assertTrue(auth.authenticate("alice-new-key").wasError());

        final var records = new ArrayList<>(capturingHandler.records());
        assertTrue(records.stream().anyMatch((final var record) -> record.getLevel() == Level.WARNING
                        && record.getMessage().contains("could not be superseded as non-current after rotation")
                        && record.getMessage().contains(staleId.toString())),
                "the supersede update failure should be logged at WARNING: " + records.stream()
                        .map(LogRecord::getMessage).toList());
        assertTrue(records.stream().anyMatch((final var record) -> record.getLevel() == Level.WARNING
                        && record.getMessage().contains(
                                "could not list credentials to supersede stale current keys for agent " + alice)),
                "the supersede listing failure should be logged at WARNING: " + records.stream()
                        .map(LogRecord::getMessage).toList());
    }

    @Test
    void createCannotMintASecondCurrentKeyForAnAgent() {
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);

        final var refused = credentials.create(aliceId, new AgentCredentialDto(aliceId.toString(), "unset",
                "second-key", null, null, null, "active", Boolean.TRUE), "another-key");
        assertTrue(refused.wasError(), "an agent that already has a current key cannot be minted another");
        assertEquals(List.of("active"), credentialStates(alice), "nothing was minted");
        assertTrue(auth.authenticate("alice-key").wasNoError());
        assertTrue(auth.authenticate("another-key").wasError());

        final var oldCredential = UUID.fromString(credentialIds(alice).get(0));
        assertTrue(lifecycle.rotateCredential(aliceId, oldCredential, null, "alice-new-key").succeeded());
        assertTrue(credentials.create(aliceId, new AgentCredentialDto(aliceId.toString(), "unset", "third-key",
                null, null, null, "active", Boolean.TRUE), "third-key").wasError(),
                "rotation history does not reopen creation either");

        final var carol = agents.create(AgentDto.of("carol", "automated", "online", "active")).response();
        final var initial = credentials.create(UUID.fromString(carol.metadata().id()),
                new AgentCredentialDto(carol.metadata().id(), "unset", "key-carol-key", null, null, null, "active",
                        Boolean.TRUE), "carol-key");
        assertTrue(initial.wasNoError(), "a brand-new agent still gets its initial current credential");
        assertTrue(initial.response().resource().isCurrent());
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
        assertTrue(lifecycle.setCredentialState(aliceId, aliceCredential, "active").succeeded(),
                "the current credential can be restored after a plain revoke");
        assertTrue(auth.authenticate("alice-key").wasNoError());
    }

    @Test
    void theLastActiveCredentialOfTheLastActiveAdministratorCannotBeRevoked() {
        final var admin = newAgent("admin", "admin-key");
        final var adminId = UUID.fromString(admin);
        final var first = UUID.fromString(credentialIds(admin).get(0));

        assertEquals("CONFLICT", lifecycle.setCredentialState(adminId, first, "revoked").code(),
                "the only credential of the last active administrator cannot go");
        assertTrue(auth.authenticate("admin-key").wasNoError());

        final var second = newAgent("Admin", "second-key");
        final var secondId = UUID.fromString(second);
        final var secondCredential = UUID.fromString(credentialIds(second).get(0));
        assertTrue(lifecycle.setCredentialState(adminId, first, "revoked").succeeded(),
                "another administrator credential remains");
        assertEquals("CONFLICT", lifecycle.setCredentialState(secondId, secondCredential, "revoked").code(),
                "now the second administrator's credential is the last one");
        assertTrue(auth.authenticate("second-key").wasNoError());

        assertTrue(lifecycle.setCredentialState(adminId, first, "active").succeeded(),
                "a plain-revoked current administrator key can be restored");
        assertTrue(auth.authenticate("admin-key").wasNoError());
        assertTrue(lifecycle.setCredentialState(secondId, secondCredential, "revoked").succeeded(),
                "with the first restored, another administrator credential remains, so the second may go");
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
    void migrationStampsTheLatestCredentialCurrentForLegacyAgents() {
        final var created = agents.create(AgentDto.of("alice", "automated", "online", "active")).response();
        final var aliceId = UUID.fromString(created.metadata().id());
        final var hasher = new Pbkdf2CredentialHasher(1000);
        final var oldHash = hasher.hash("legacy-old-key").response();
        final var oldSeed = credentialStore.create((final var e) -> { }, AetherPrincipal.system(),
                new AgentCredentialDto(aliceId.toString(), oldHash, "legacy-old", null, null,
                        "2026-01-01T00:00:00Z", "revoked", null)).response();
        final var latestHash = hasher.hash("legacy-key").response();
        final var latestSeed = credentialStore.create((final var e) -> { }, AetherPrincipal.system(),
                new AgentCredentialDto(aliceId.toString(), latestHash, "legacy", null, null,
                        "2026-02-01T00:00:00Z", "revoked", null)).response();
        final var latestId = UUID.fromString(latestSeed.metadata().id());
        final var oldId = UUID.fromString(oldSeed.metadata().id());

        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, latestId, "active").code(),
                "an unstamped credential is not current until the migration runs");

        final var migrated = credentials.migrateCurrentKeys();
        assertTrue(migrated.wasNoError());
        assertEquals(2, migrated.response().intValue(), "both unstamped flags are written");
        assertEquals(0, credentials.migrateCurrentKeys().response().intValue(), "the migration is idempotent");
        assertTrue(credentials.get(latestId).response().resource().isCurrent(), "the latest issued key is current");
        assertFalse(credentials.get(oldId).response().resource().isCurrent());

        assertTrue(lifecycle.setCredentialState(aliceId, latestId, "active").succeeded(),
                "the plain-revoked latest key can be restored once stamped");
        assertTrue(auth.authenticate("legacy-key").wasNoError());
        assertTrue(auth.authenticate("legacy-old-key").wasError());
        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, oldId, "active").code(),
                "the older key stays unrestorable");
        assertEquals(1, credentialCurrents(aliceId.toString()).stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential after the migration");
    }

    @Test
    void migrationMakesTheLatestIssuedCredentialCurrentEvenWhenAnOlderOneIsStamped() {
        final var created = agents.create(AgentDto.of("alice", "automated", "online", "active")).response();
        final var alice = created.metadata().id();
        final var aliceId = UUID.fromString(alice);
        final var stampedId = UUID.fromString(seedCredential(alice, "stamped-key", "revoked", Boolean.TRUE,
                "2026-01-01T00:00:00Z"));
        final var newerId = UUID.fromString(seedCredential(alice, "newer-key", "revoked", null,
                "2026-02-01T00:00:00Z"));

        final var migrated = credentials.migrateCurrentKeys();
        assertTrue(migrated.wasNoError());
        assertEquals(2, migrated.response().intValue(), "both flags are normalized to the latest issued");
        assertEquals(0, credentials.migrateCurrentKeys().response().intValue(), "the migration is idempotent");
        assertFalse(credentials.get(stampedId).response().resource().isCurrent(),
                "the older stamped credential does not stay current");
        assertTrue(credentials.get(newerId).response().resource().isCurrent(),
                "the latest issued credential becomes current");

        assertTrue(lifecycle.setCredentialState(aliceId, newerId, "active").succeeded(),
                "the latest issued revoked key can be restored once the migration has run");
        assertTrue(auth.authenticate("newer-key").wasNoError());
        assertTrue(auth.authenticate("stamped-key").wasError());
        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, stampedId, "active").code(),
                "the older non-current key stays unrestorable");
        assertEquals(1, credentialCurrents(alice).stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential after the migration");
    }

    @Test
    void migrationMakesTheLatestIssuedCredentialCurrentWhenSeveralAreStamped() {
        final var created = agents.create(AgentDto.of("alice", "automated", "online", "active")).response();
        final var alice = created.metadata().id();
        final var aliceId = UUID.fromString(alice);
        final var oldestStampedId = UUID.fromString(seedCredential(alice, "oldest-stamped-key", "revoked",
                Boolean.TRUE, "2026-01-01T00:00:00Z"));
        final var latestStampedId = UUID.fromString(seedCredential(alice, "latest-stamped-key", "revoked",
                Boolean.TRUE, "2026-02-01T00:00:00Z"));
        final var newerId = UUID.fromString(seedCredential(alice, "newer-key", "revoked", null,
                "2026-03-01T00:00:00Z"));

        final var migrated = credentials.migrateCurrentKeys();
        assertTrue(migrated.wasNoError());
        assertEquals(3, migrated.response().intValue(),
                "both stamped flags are cleared and the latest issued flag is written true");
        assertEquals(0, credentials.migrateCurrentKeys().response().intValue(), "the migration is idempotent");
        assertFalse(credentials.get(oldestStampedId).response().resource().isCurrent());
        assertFalse(credentials.get(latestStampedId).response().resource().isCurrent(),
                "a stamped flag does not outrank a newer issued credential");
        assertTrue(credentials.get(newerId).response().resource().isCurrent(),
                "the latest issued credential becomes current");

        assertTrue(lifecycle.setCredentialState(aliceId, newerId, "active").succeeded(),
                "the latest issued revoked key can be restored once the migration has run");
        assertTrue(auth.authenticate("newer-key").wasNoError());
        assertTrue(auth.authenticate("oldest-stamped-key").wasError());
        assertTrue(auth.authenticate("latest-stamped-key").wasError());
        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, oldestStampedId, "active").code(),
                "an earlier stamped key cleared by the migration stays unrestorable");
        assertEquals("CONFLICT", lifecycle.setCredentialState(aliceId, latestStampedId, "active").code(),
                "a later stamped key cleared by the migration stays unrestorable");
        assertEquals(1, credentialCurrents(alice).stream().filter(Boolean::booleanValue).count(),
                "exactly one current credential after the migration");
    }

    @Test
    void inventoryListsEveryAgentWithRolesCredentialStatesAndNoSecrets() {
        final var admin = newAgent("admin", "admin-key");
        final var bob = newAgent("Bob", "bob-key");
        final var alice = newAgent("alice", "alice-key");
        final var aliceId = UUID.fromString(alice);
        assertTrue(lifecycle.rotateCredential(aliceId, UUID.fromString(credentialIds(alice).get(0)), null,
                "alice-key-2").succeeded(), "rotation leaves a revoked non-current history entry");
        final var extra = credentialIds(alice).get(1);
        assertTrue(agents.updateCapabilities(aliceId, "archive").wasNoError());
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
        assertEquals(List.of(new AgentInventoryEntry.CredentialState(credentialIds(admin).get(0), "active", true)),
                adminEntry.credentials());
        assertNull(adminEntry.lastSeen(), "never authenticated");

        final var aliceEntry = entries.get(1);
        assertEquals("suspended", aliceEntry.status());
        assertEquals(List.of("archive"), aliceEntry.roles());
        assertEquals(List.of("active", "revoked"), aliceEntry.credentials().stream()
                .map(AgentInventoryEntry.CredentialState::state).sorted().toList());
        assertEquals(credentialIds(alice), aliceEntry.credentials().stream()
                .map(AgentInventoryEntry.CredentialState::id).toList());
        assertEquals(1, aliceEntry.credentials().stream()
                .filter(AgentInventoryEntry.CredentialState::current).count(),
                "exactly one current credential in the inventory");
        assertEquals(extra, aliceEntry.credentials().stream()
                .filter(AgentInventoryEntry.CredentialState::current).findFirst().orElseThrow().id());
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

    private String seedCredential(final String agentId, final String key, final String state,
            final Boolean current, final String revokedAt) {
        final var hash = new Pbkdf2CredentialHasher(1000).hash(key).response();
        final var seeded = credentialStore.create((final var e) -> { }, AetherPrincipal.system(),
                new AgentCredentialDto(agentId, hash, "key-" + key, null, null, revokedAt, state, current));
        assertTrue(seeded.wasNoError(), "the seeded credential is stored");
        return seeded.response().metadata().id();
    }

    private String addCredential(final UUID agentId, final String key) {
        final var created = credentials.create(agentId, new AgentCredentialDto(agentId.toString(), "unset",
                "key-" + key, null, null, null, "active", Boolean.TRUE), key);
        assertTrue(created.wasNoError());
        return created.response().metadata().id();
    }

    private List<String> credentialIds(final String agentId) {
        return lifecycle.inventory().response().stream()
                .filter((final var entry) -> entry.id().equals(agentId))
                .findFirst().orElseThrow().credentials().stream()
                .map(AgentInventoryEntry.CredentialState::id).toList();
    }

    private List<Boolean> credentialCurrents(final String agentId) {
        return lifecycle.inventory().response().stream()
                .filter((final var entry) -> entry.id().equals(agentId))
                .findFirst().orElseThrow().credentials().stream()
                .map(AgentInventoryEntry.CredentialState::current).toList();
    }

    private List<String> credentialStates(final String agentId) {
        return lifecycle.inventory().response().stream()
                .filter((final var entry) -> entry.id().equals(agentId))
                .findFirst().orElseThrow().credentials().stream()
                .map(AgentInventoryEntry.CredentialState::state).toList();
    }

    /**
     * Credential store that refuses updates for chosen ids, to exercise rotation's compensating
     * withdrawal and the stale-current supersede failure deterministically.
     */
    private static final class FailingCredentialStore implements AgentCredentialDtoStore {
        private final AgentCredentialDtoStore delegate;
        private final Set<String> refusedUpdateIds = new HashSet<>();
        private boolean listsRefused;
        private boolean allUpdatesRefused;

        private FailingCredentialStore(final AgentCredentialDtoStore delegate) {
            this.delegate = delegate;
        }

        private void refuseUpdatesFor(final String id) {
            refusedUpdateIds.add(id);
        }

        private void clearRefusedUpdates() {
            refusedUpdateIds.clear();
            allUpdatesRefused = false;
        }

        private void refuseAllUpdates() {
            allUpdatesRefused = true;
        }

        private void refuseLists() {
            listsRefused = true;
        }

        private void clearRefusedLists() {
            listsRefused = false;
        }

        @Override
        public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> create(final ExceptionalListener onError,
                final AetherPrincipal principal, final AgentCredentialDto resource) {
            return delegate.create(onError, principal, resource);
        }

        @Override
        public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> create(final ExceptionalListener onError,
                final AetherPrincipal principal, final AgentCredentialDto resource, final String id) {
            return delegate.create(onError, principal, resource, id);
        }

        @Override
        public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> read(final ExceptionalListener onError,
                final AetherPrincipal principal, final String id) {
            return delegate.read(onError, principal, id);
        }

        @Override
        public ExceptionalResponse<List<AetherPersisted<AgentCredentialDto>>> list(
                final ExceptionalListener onError, final AetherPrincipal principal) {
            if (listsRefused) {
                return ExceptionalResponse.failure();
            }
            return delegate.list(onError, principal);
        }

        @Override
        public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> update(final ExceptionalListener onError,
                final AetherPrincipal principal, final String id, final AgentCredentialDto resource,
                final String expectedVersion, final UpdateOptions options) {
            if (allUpdatesRefused || refusedUpdateIds.contains(id)) {
                return ExceptionalResponse.failure();
            }
            return delegate.update(onError, principal, id, resource, expectedVersion, options);
        }

        @Override
        public ExceptionalResponse<AetherAck> delete(final ExceptionalListener onError,
                final AetherPrincipal principal, final String id) {
            return delegate.delete(onError, principal, id);
        }
    }

    private static final class CapturingLogHandler extends Handler {
        private final List<LogRecord> records = Collections.synchronizedList(new ArrayList<>());

        private List<LogRecord> records() {
            return records;
        }

        @Override
        public void publish(final LogRecord record) {
            if (isLoggable(record)) {
                records.add(record);
            }
        }

        @Override
        public void flush() {
            // Nothing is buffered.
        }

        @Override
        public void close() {
            // Nothing to release.
        }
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
