package org.dempsay.agenthub.core.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentCredentialDtoStore;
import org.dempsay.agenthub.core.port.CredentialHashPort;
import org.dempsay.agenthub.core.port.CredentialServicePort;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Default credential service using Aether stores and a hash port.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public class CredentialServiceImpl implements CredentialServicePort {
    private final AgentCredentialDtoStore store;
    private final CredentialHashPort hashPort;
    private final NotificationPort notifications;
    private final Object rotateLock = new Object();

    public CredentialServiceImpl(final AgentCredentialDtoStore store, final CredentialHashPort hashPort) {
        this(store, hashPort, new NoOpNotificationPort());
    }

    /**
     * Creates the service with an agent-change notification sink.
     *
     * @param store credential store
     * @param hashPort credential hasher
     * @param notifications sink notified with the owning agent's id after a successful create,
     *                      revoke, or rotate; null means no notifications
     */
    public CredentialServiceImpl(final AgentCredentialDtoStore store, final CredentialHashPort hashPort,
            final NotificationPort notifications) {
        this.store = store;
        this.hashPort = hashPort;
        this.notifications = notifications == null ? new NoOpNotificationPort() : notifications;
    }

    @Override
    public ExceptionalResponse<AetherPersisted<AgentCredentialDto>> create(final UUID agentId, final AgentCredentialDto dto,
            final String plaintextKey) {
        final var hashedKey = hashPort.hash(plaintextKey);
        if (hashedKey.wasError()) {
            return ExceptionalResponse.failure();
        }

        final var newCredential = new AgentCredentialDto(
                agentId.toString(),
                hashedKey.response(),
                dto.label(),
                dto.lastUsedAt(),
                dto.expiresAt(),
                null,
                "active");

        final var response = store.create(e -> { }, AetherPrincipal.system(), newCredential);
        if (response.wasNoError()) {
            notifications.notifyAgentChanged(agentId.toString());
            return ExceptionalResponse.success(response.response());
        } else {
            return ExceptionalResponse.failure();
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
        synchronized (rotateLock) {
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
                    "active");

            final var created = store.create(e -> { }, AetherPrincipal.system(), newCredential);
            if (created.wasError()) {
                return ExceptionalResponse.failure();
            }

            if (revokePersisted(credentialId, old.response(), Instant.now().toString()).wasError()) {
                // The old credential is still the valid one, so withdraw the replacement just made
                // rather than leave two live keys behind a failed rotation.
                revokePersisted(UUID.fromString(created.response().metadata().id()), created.response(),
                        Instant.now().toString());
                return ExceptionalResponse.failure();
            }

            notifications.notifyAgentChanged(oldCredential.agentId());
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
        final var revoked = revokePersisted(credentialId, existing.response(), at);
        if (revoked.wasNoError()) {
            notifications.notifyAgentChanged(existing.response().resource().agentId());
        }
        return revoked;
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
            final AetherPersisted<AgentCredentialDto> existing, final String revokedAt) {
        final var current = existing.resource();
        final var revoked = new AgentCredentialDto(
                current.agentId(),
                current.keyHash(),
                current.label(),
                current.lastUsedAt(),
                current.expiresAt(),
                revokedAt,
                "revoked");

        final var response = store.update(e -> { }, AetherPrincipal.system(), credentialId.toString(),
                revoked, existing.metadata().version(), UpdateOptions.defaults());
        if (response.wasNoError()) {
            return ExceptionalResponse.success(response.response());
        } else {
            return ExceptionalResponse.failure();
        }
    }
}
