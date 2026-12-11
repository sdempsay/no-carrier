package org.dempsay.agenthub.core.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentCredentialDtoStore;
import org.dempsay.agenthub.core.port.CredentialHashPort;
import org.dempsay.agenthub.core.port.CredentialServicePort;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Default credential service using Aether stores and a hash port.
 *
 * <p>Every write that can move the current flag runs under one lock, and the writes themselves refuse to
 * create a second current credential for one agent: creation is refused for an agent that already has a
 * current (or any active) credential, rotation revokes the old credential and makes the replacement
 * current, and restore is refused for anything but the current credential while another key is active.
 * The one exception is superseding a stale current credential left by data from before the flag existed:
 * if listing the credentials or clearing that stale flag fails after rotation has already made the
 * replacement live and current, the failure is logged and the rotation still succeeds, so two credentials
 * can be temporarily current until the next migration run repairs the flag. The another-active check
 * still refuses to restore the stale credential while the replacement is active.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public class CredentialServiceImpl implements CredentialServicePort {
    private static final Logger LOG = Logger.getLogger(CredentialServiceImpl.class.getName());

    private final AgentCredentialDtoStore store;
    private final CredentialHashPort hashPort;
    private final Object lock = new Object();

    public CredentialServiceImpl(final AgentCredentialDtoStore store, final CredentialHashPort hashPort) {
        this.store = store;
        this.hashPort = hashPort;
    }

    @Override
    public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> create(final UUID agentId, final AgentCredentialDto dto,
            final String plaintextKey) {
        final var hashedKey = hashPort.hash(plaintextKey);
        if (hashedKey.wasError()) {
            return ExceptionalResponse.failure();
        }

        synchronized (lock) {
            final var listed = store.list(e -> { }, AetherPrincipal.system());
            if (listed.wasError()) {
                return ExceptionalResponse.failure();
            }
            final var taken = listed.response().stream()
                    .anyMatch((final var row) -> agentId.toString().equals(row.resource().agentId())
                            && (row.resource().isCurrent() || "active".equals(row.resource().state())));
            if (taken) {
                return ExceptionalResponse.failure();
            }

            final var newCredential = new AgentCredentialDto(
                    agentId.toString(),
                    hashedKey.response(),
                    dto.label(),
                    dto.lastUsedAt(),
                    dto.expiresAt(),
                    null,
                    "active",
                    Boolean.TRUE);

            final var response = store.create(e -> { }, AetherPrincipal.system(), newCredential);
            if (response.wasNoError()) {
                return ExceptionalResponse.success(response.response());
            } else {
                return ExceptionalResponse.failure();
            }
        }
    }

    @Override
    public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> rotate(final UUID credentialId, final AgentCredentialDto dto,
            final String plaintextKey) {
        if (credentialId == null || dto == null || plaintextKey == null || plaintextKey.isBlank()) {
            return ExceptionalResponse.failure();
        }
        // Hashing touches no store, so it stays outside the lock. The state check, the create, and
        // the revocation of the old credential run under one lock: a concurrent rotation of the same
        // credential waits, then finds the old credential revoked and fails without minting a second
        // replacement, so exactly one rotation succeeds.
        final var hashedKey = hashPort.hash(plaintextKey);
        if (hashedKey.wasError()) {
            return ExceptionalResponse.failure();
        }
        synchronized (lock) {
            final var old = store.read(e -> { }, AetherPrincipal.system(), credentialId.toString());
            if (old.wasError()) {
                return ExceptionalResponse.failure();
            }
            final var oldCredential = old.response().resource();
            if (!"active".equals(oldCredential.state())) {
                return ExceptionalResponse.failure();
            }

            final var label = dto.label() == null || dto.label().isBlank() ? oldCredential.label() : dto.label();
            final var newCredential = new AgentCredentialDto(
                    oldCredential.agentId(),
                    hashedKey.response(),
                    label,
                    null,
                    dto.expiresAt(),
                    null,
                    "active",
                    Boolean.TRUE);

            final var created = store.create(e -> { }, AetherPrincipal.system(), newCredential);
            if (created.wasError()) {
                return ExceptionalResponse.failure();
            }

            if (revokePersisted(credentialId, old.response(), Instant.now().toString(), Boolean.FALSE).wasError()) {
                // The old credential is still the valid one and stays current, so withdraw the
                // replacement just made as revoked and non-current rather than leave two live keys
                // (or the wrong current key) behind a failed rotation.
                revokePersisted(UUID.fromString(created.response().metadata().id()), created.response(),
                        Instant.now().toString(), Boolean.FALSE);
                return ExceptionalResponse.failure();
            }
            supersedeOtherCurrents(oldCredential.agentId(), created.response().metadata().id());

            return ExceptionalResponse.success(created.response());
        }
    }

    @Override
    public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> revoke(final UUID credentialId, final String revokedAt) {
        final var existing = store.read(e -> { }, AetherPrincipal.system(), credentialId.toString());
        if (existing.wasError()) {
            return ExceptionalResponse.failure();
        }

        final var at = revokedAt == null || revokedAt.isBlank() ? Instant.now().toString() : revokedAt;
        // A plain revoke keeps the current flag: a revoked current credential stays restorable.
        return revokePersisted(credentialId, existing.response(), at, existing.response().resource().current());
    }

    @Override
    public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> restore(final UUID credentialId) {
        if (credentialId == null) {
            return ExceptionalResponse.failure();
        }
        synchronized (lock) {
            final var existing = store.read(e -> { }, AetherPrincipal.system(), credentialId.toString());
            if (existing.wasError()) {
                return ExceptionalResponse.failure();
            }
            final var current = existing.response().resource();
            if (!"revoked".equals(current.state()) || !current.isCurrent()) {
                return ExceptionalResponse.failure();
            }
            final var listed = store.list(e -> { }, AetherPrincipal.system());
            if (listed.wasError()) {
                return ExceptionalResponse.failure();
            }
            final var anotherActive = listed.response().stream()
                    .anyMatch((final var row) -> !row.metadata().id().equals(credentialId.toString())
                            && current.agentId().equals(row.resource().agentId())
                            && "active".equals(row.resource().state()));
            if (anotherActive) {
                return ExceptionalResponse.failure();
            }
            final var restored = current.withState("active", null, true);
            final var response = store.update(e -> { }, AetherPrincipal.system(), credentialId.toString(),
                    restored, existing.response().metadata().version(), UpdateOptions.defaults());
            if (response.wasNoError()) {
                return ExceptionalResponse.success(response.response());
            } else {
                return ExceptionalResponse.failure();
            }
        }
    }

    @Override
    public ExceptionalResponse<Integer> migrateCurrentKeys() {
        synchronized (lock) {
            final var listed = store.list(e -> { }, AetherPrincipal.system());
            if (listed.wasError()) {
                return ExceptionalResponse.failure();
            }
            final Map<String, List<AetherPersisted<AgentCredentialDto>>> byAgent = new LinkedHashMap<>();
            for (final var row : listed.response()) {
                byAgent.computeIfAbsent(row.resource().agentId(), (final var key) -> new ArrayList<>()).add(row);
            }
            int changed = 0;
            for (final var held : byAgent.values()) {
                final var sorted = held.stream()
                        .sorted(Comparator.comparing((final AetherPersisted<AgentCredentialDto> row) ->
                                row.metadata().createdAt()).thenComparing((final var row) -> row.metadata().id()))
                        .toList();
                final var stamped = sorted.stream().filter((final var row) -> row.resource().isCurrent()).toList();
                final var current = stamped.size() == 1 ? stamped.get(0)
                        : stamped.isEmpty() ? sorted.get(sorted.size() - 1) : stamped.get(stamped.size() - 1);
                for (final var row : sorted) {
                    final var want = row.metadata().id().equals(current.metadata().id());
                    if (!Objects.equals(row.resource().current(), want)) {
                        final var resource = row.resource();
                        final var updated = new AgentCredentialDto(resource.agentId(), resource.keyHash(),
                                resource.label(), resource.lastUsedAt(), resource.expiresAt(),
                                resource.revokedAt(), resource.state(), want);
                        final var response = store.update(e -> { }, AetherPrincipal.system(),
                                row.metadata().id(), updated, row.metadata().version(),
                                UpdateOptions.defaults());
                        if (response.wasError()) {
                            return ExceptionalResponse.failure();
                        }
                        changed++;
                    }
                }
            }
            return ExceptionalResponse.success(Integer.valueOf(changed));
        }
    }

    @Override
    public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> get(final UUID credentialId) {
        final var response = store.read(e -> { }, AetherPrincipal.system(), credentialId.toString());
        if (response.wasNoError()) {
            return ExceptionalResponse.success(response.response());
        } else {
            return ExceptionalResponse.failure();
        }
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<AgentCredentialDto>>> list() {
        return store.list(e -> { }, AetherPrincipal.system());
    }

    private ExceptionalResponse<AetherPersisted<AgentCredentialDto>> revokePersisted(final UUID credentialId,
            final AetherPersisted<AgentCredentialDto> existing, final String revokedAt, final Boolean currentFlag) {
        final var current = existing.resource();
        final var revoked = new AgentCredentialDto(
                current.agentId(),
                current.keyHash(),
                current.label(),
                current.lastUsedAt(),
                current.expiresAt(),
                revokedAt,
                "revoked",
                currentFlag);

        final var response = store.update(e -> { }, AetherPrincipal.system(), credentialId.toString(),
                revoked, existing.metadata().version(), UpdateOptions.defaults());
        if (response.wasNoError()) {
            return ExceptionalResponse.success(response.response());
        } else {
            return ExceptionalResponse.failure();
        }
    }

    // Rotation leaves the replacement as the agent's only current credential, so any other credential
    // still stamped current (only possible on data from before the flag existed) is superseded here.
    // Its state is untouched; only the flag moves.
    private void supersedeOtherCurrents(final String agentId, final String keepId) {
        final var listed = store.list(e -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            LOG.warning("could not list credentials to supersede stale current keys for agent " + agentId);
            return;
        }
        for (final var row : listed.response()) {
            final var resource = row.resource();
            if (agentId.equals(resource.agentId()) && !keepId.equals(row.metadata().id()) && resource.isCurrent()) {
                final var superseded = new AgentCredentialDto(resource.agentId(), resource.keyHash(),
                        resource.label(), resource.lastUsedAt(), resource.expiresAt(), resource.revokedAt(),
                        resource.state(), Boolean.FALSE);
                final var updated = store.update(e -> { }, AetherPrincipal.system(), row.metadata().id(), superseded,
                        row.metadata().version(), UpdateOptions.defaults());
                if (updated.wasError()) {
                    // Logged rather than failing the rotation: the replacement is already the live
                    // current key, and the another-active check still refuses to restore the stale
                    // row while it is active. The next migration run repairs the flag.
                    LOG.warning("credential " + row.metadata().id() + " for agent " + agentId
                            + " could not be superseded as non-current after rotation");
                }
            }
        }
    }
}
