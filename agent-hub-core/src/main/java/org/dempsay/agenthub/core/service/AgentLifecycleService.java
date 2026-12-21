package org.dempsay.agenthub.core.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.core.BoardCapabilities;
import org.dempsay.agenthub.core.port.AgentInventoryEntry;
import org.dempsay.agenthub.core.port.AgentLifecyclePort;
import org.dempsay.agenthub.core.port.AgentRegistryPort;
import org.dempsay.agenthub.core.port.CredentialServicePort;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Default suspend, revoke, restore, and inventory service over the agent registry and credential service.
 *
 * <p>The last-administrator checks and the writes they protect run under one lock, so two concurrent calls
 * cannot each pass the check and together remove every administrator.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class AgentLifecycleService implements AgentLifecyclePort {
    private static final String NOT_FOUND = "NOT_FOUND";
    private static final String VALIDATION = "VALIDATION";
    private static final String CONFLICT = "CONFLICT";
    private static final String INTERNAL = "INTERNAL";
    private static final String ACTIVE = "active";
    private static final String REVOKED = "revoked";
    private static final Set<String> AGENT_STATES = Set.of(ACTIVE, "suspended", REVOKED);

    private final AgentRegistryPort agents;
    private final CredentialServicePort credentials;
    private final Object lock = new Object();

    /**
     * Creates the service.
     *
     * @param agents agent registry
     * @param credentials credential service
     */
    public AgentLifecycleService(final AgentRegistryPort agents, final CredentialServicePort credentials) {
        this.agents = agents;
        this.credentials = credentials;
    }

    @Override
    public Outcome<AetherPersisted<AgentDto>> setAgentState(final UUID agentId, final String lifecycleState) {
        if (!AGENT_STATES.contains(lifecycleState)) {
            return Outcome.fail(VALIDATION, "lifecycleState must be one of active, suspended, revoked");
        }
        synchronized (lock) {
            final var found = agents.get(agentId);
            if (found.wasError()) {
                return Outcome.fail(NOT_FOUND, "Agent not found");
            }
            final var agent = found.response().resource();
            if (lifecycleState.equals(agent.lifecycleState())) {
                return Outcome.fail(CONFLICT, "Agent is already " + lifecycleState);
            }
            if (ACTIVE.equals(agent.lifecycleState()) && isAdmin(agent)) {
                final var remaining = activeAdminCredentials(agentId.toString(), null);
                if (remaining.wasError()) {
                    return Outcome.fail(INTERNAL, "Failed to check the remaining administrators");
                }
                if (remaining.response().intValue() == 0) {
                    return Outcome.fail(CONFLICT, "The last active administrator cannot be " + lifecycleState);
                }
            }
            final var updated = agents.updateLifecycle(agentId, lifecycleState);
            if (updated.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to update the agent");
            }
            return Outcome.ok(updated.response());
        }
    }

    @Override
    public Outcome<AetherPersisted<AgentCredentialDto>> setCredentialState(final UUID agentId,
            final UUID credentialId, final String state) {
        if (!ACTIVE.equals(state) && !REVOKED.equals(state)) {
            return Outcome.fail(VALIDATION, "state must be one of active, revoked");
        }
        synchronized (lock) {
            final var found = credentials.get(credentialId);
            if (found.wasError() || !agentId.toString().equals(found.response().resource().agentId())) {
                return Outcome.fail(NOT_FOUND, "Credential not found");
            }
            final var credential = found.response().resource();
            final var current = credential.state();
            if (state.equals(current)) {
                return Outcome.fail(CONFLICT, "Credential is already " + state);
            }
            if (REVOKED.equals(state)) {
                return revoke(agentId, credentialId, current);
            }
            return restore(agentId, credentialId, credential);
        }
    }

    @Override
    public Outcome<AetherPersisted<AgentCredentialDto>> rotateCredential(final UUID agentId, final UUID credentialId,
            final String label, final String plaintextKey) {
        if (plaintextKey == null || plaintextKey.isBlank()) {
            return Outcome.fail(VALIDATION, "A replacement key is required");
        }
        if (agentId == null || credentialId == null) {
            return Outcome.fail(NOT_FOUND, "Credential not found");
        }
        final var wanted = label == null ? null : label.trim();
        if (wanted != null && wanted.length() > 100) {
            return Outcome.fail(VALIDATION, "label must be at most 100 characters");
        }
        synchronized (lock) {
            final var found = credentials.get(credentialId);
            if (found.wasError() || !agentId.toString().equals(found.response().resource().agentId())) {
                return Outcome.fail(NOT_FOUND, "Credential not found");
            }
            final var current = found.response().resource();
            if (!ACTIVE.equals(current.state())) {
                return Outcome.fail(CONFLICT, "Only an active credential can be rotated");
            }
            if (!current.isCurrent()) {
                return Outcome.fail(CONFLICT, "Only the agent's current credential can be rotated");
            }
            final var resolvedLabel = wanted == null || wanted.isBlank() ? current.label() : wanted;
            final var replacement = new AgentCredentialDto(agentId.toString(), "unset", resolvedLabel, null,
                    current.expiresAt(), null, ACTIVE, Boolean.TRUE);
            final var rotated = credentials.rotate(credentialId, replacement, plaintextKey);
            if (rotated.wasError()) {
                // A rotation that raced past this service (through the credential port directly) has
                // already revoked the old credential; report that as the conflict it is.
                final var now = credentials.get(credentialId);
                if (now.wasNoError() && !ACTIVE.equals(now.response().resource().state())) {
                    return Outcome.fail(CONFLICT, "Only an active credential can be rotated");
                }
                return Outcome.fail(INTERNAL, "Failed to rotate the credential");
            }
            return Outcome.ok(rotated.response());
        }
    }

    private Outcome<AetherPersisted<AgentCredentialDto>> revoke(final UUID agentId, final UUID credentialId,
            final String current) {
        if (ACTIVE.equals(current)) {
            final var owner = agents.get(agentId);
            if (owner.wasNoError() && ACTIVE.equals(owner.response().resource().lifecycleState())
                    && isAdmin(owner.response().resource())) {
                final var remaining = activeAdminCredentials(null, credentialId.toString());
                if (remaining.wasError()) {
                    return Outcome.fail(INTERNAL, "Failed to check the remaining administrator credentials");
                }
                if (remaining.response().intValue() == 0) {
                    return Outcome.fail(CONFLICT, "The last active administrator credential cannot be revoked");
                }
            }
        }
        final var revoked = credentials.revoke(credentialId, null);
        if (revoked.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to revoke the credential");
        }
        return Outcome.ok(revoked.response());
    }

    private Outcome<AetherPersisted<AgentCredentialDto>> restore(final UUID agentId, final UUID credentialId,
            final AgentCredentialDto credential) {
        // Only the current credential in revoked state can come back. A rotated-away key is
        // non-current and stays dead forever, and an expired credential is not restorable either.
        if (!REVOKED.equals(credential.state())) {
            return Outcome.fail(CONFLICT, "A credential that is " + credential.state() + " cannot be restored");
        }
        if (!credential.isCurrent()) {
            return Outcome.fail(CONFLICT,
                    "A credential that is not the agent's current key cannot be restored");
        }
        // Restoring must never yield two active keys: the current credential is the only candidate,
        // and it is refused while any other credential for the agent is active.
        final var listed = credentials.list();
        if (listed.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to check the agent's credentials");
        }
        final var anotherActive = listed.response().stream()
                .anyMatch((final var row) -> !row.metadata().id().equals(credentialId.toString())
                        && agentId.toString().equals(row.resource().agentId())
                        && ACTIVE.equals(row.resource().state()));
        if (anotherActive) {
            return Outcome.fail(CONFLICT, "Another credential is active for this agent");
        }
        final var restored = credentials.restore(credentialId);
        if (restored.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to restore the credential");
        }
        return Outcome.ok(restored.response());
    }

    @Override
    public ExceptionalResponse<List<AgentInventoryEntry>> inventory() {
        final var listedAgents = agents.list();
        final var listedCredentials = credentials.list();
        if (listedAgents.wasError() || listedCredentials.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var byAgent = new TreeMap<String, List<AgentInventoryEntry.CredentialState>>();
        listedCredentials.response().stream()
                .sorted(Comparator.comparing((final AetherPersisted<AgentCredentialDto> row) ->
                        row.metadata().createdAt()).thenComparing((final var row) -> row.metadata().id()))
                .forEach((final var row) -> byAgent
                        .computeIfAbsent(row.resource().agentId(), (final var key) -> new ArrayList<>())
                        .add(new AgentInventoryEntry.CredentialState(row.metadata().id(), row.resource().state(),
                                row.resource().isCurrent())));
        final var entries = listedAgents.response().stream()
                .sorted(Comparator.comparing((final AetherPersisted<AgentDto> row) ->
                        row.resource().name().toLowerCase(Locale.ROOT))
                        .thenComparing((final var row) -> row.metadata().id()))
                .map((final var row) -> toEntry(row, byAgent.getOrDefault(row.metadata().id(), List.of())))
                .toList();
        return ExceptionalResponse.success(entries);
    }

    private static AgentInventoryEntry toEntry(final AetherPersisted<AgentDto> row,
            final List<AgentInventoryEntry.CredentialState> held) {
        final var agent = row.resource();
        final var roles = new ArrayList<String>();
        if (isAdmin(agent)) {
            roles.add("admin");
        }
        roles.addAll(BoardCapabilities.parse(agent.capabilities()));
        return new AgentInventoryEntry(row.metadata().id(), agent.name(), agent.lifecycleState(),
                List.copyOf(roles), List.copyOf(held), agent.lastSeen());
    }

    /**
     * Counts active credentials that belong to active administrators, leaving out one agent or one
     * credential. This is what would still be able to administer the board after a change.
     */
    private ExceptionalResponse<Integer> activeAdminCredentials(final String excludedAgentId,
            final String excludedCredentialId) {
        final var listedAgents = agents.list();
        final var listedCredentials = credentials.list();
        if (listedAgents.wasError() || listedCredentials.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var admins = new HashSet<String>();
        for (final var row : listedAgents.response()) {
            if (ACTIVE.equals(row.resource().lifecycleState()) && isAdmin(row.resource())
                    && !row.metadata().id().equals(excludedAgentId)) {
                admins.add(row.metadata().id());
            }
        }
        int count = 0;
        for (final var row : listedCredentials.response()) {
            if (ACTIVE.equals(row.resource().state()) && admins.contains(row.resource().agentId())
                    && !row.metadata().id().equals(excludedCredentialId)) {
                count++;
            }
        }
        return ExceptionalResponse.success(Integer.valueOf(count));
    }

    private static boolean isAdmin(final AgentDto agent) {
        return BootstrapCredentialService.ADMIN_NAME.equalsIgnoreCase(agent.name());
    }
}
