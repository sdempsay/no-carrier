package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Administrator operations that suspend, revoke, and restore agents, revoke credentials, and the inventory
 * that shows their state.
 *
 * <p>Every change is soft. Nothing is deleted, the agent keeps its id and its history, and a
 * suspended or revoked agent can be made active again. A suspended or revoked agent fails
 * authentication and is not woken, because the board only treats an {@code active} agent as one. A
 * credential change never touches the agent, and an agent change never touches its credentials, so
 * reactivating an agent leaves a credential that was revoked on its own still revoked.
 *
 * <p>The board never lets the last active administrator, or the last active credential of an active
 * administrator, be suspended or revoked. This port does not check who is asking; the caller must
 * already have confirmed administrator rights and must write the audit row.
 *
 * <p>Failures carry an {@link Outcome} code: {@code NOT_FOUND}, {@code VALIDATION}, {@code CONFLICT},
 * or {@code INTERNAL}.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface AgentLifecyclePort {
    /**
     * Moves an agent to {@code active}, {@code suspended}, or {@code revoked}.
     *
     * @param agentId agent metadata id
     * @param lifecycleState target state
     * @return the updated agent; {@code VALIDATION} for any other target; {@code NOT_FOUND} for an unknown
     *     agent; {@code CONFLICT} when the agent is already in that state or is the last active administrator
     */
    Outcome<AetherPersisted<AgentDto>> setAgentState(UUID agentId, String lifecycleState);

    /**
     * Revokes a credential. A plain revoke of the agent's current credential can be undone by restoring
     * it (see {@code active} below) until the credential is rotated away; a non-current credential (for
     * example a rotated-away key) can never be made active again, so an agent never has more than one
     * live key.
     *
     * @param agentId agent that must own the credential
     * @param credentialId credential metadata id
     * @param state {@code revoked} or {@code active}
     * @return the updated credential; {@code VALIDATION} for any other target; {@code NOT_FOUND} when the
     *     credential does not exist or belongs to another agent; {@code CONFLICT} when it is already in that
     *     state, cannot be restored, or is the last active credential of the last active administrator
     */
    Outcome<AetherPersisted<AgentCredentialDto>> setCredentialState(UUID agentId, UUID credentialId, String state);

    /**
     * Rotates one active credential: creates a replacement credential for the same agent and revokes
     * the old one in the same operation, so the old key fails authentication on the very next request.
     *
     * <p>The check and the rotation run under one lock, so concurrent rotations of the same credential
     * produce exactly one success; the rest find the old credential revoked. The replacement keeps the
     * old credential's expiry, and its label unless {@code label} names a new one.
     *
     * @param agentId agent that must own the credential
     * @param credentialId credential metadata id to rotate
     * @param label label for the replacement credential, or null or blank to keep the old label
     * @param plaintextKey the raw replacement API key; hashed before persistence and never echoed back
     * @return the new credential; {@code NOT_FOUND} when the credential does not exist or belongs to
     *     another agent; {@code CONFLICT} when it is not active (already revoked or expired);
     *     {@code VALIDATION} for a blank key or an over-long label; {@code INTERNAL} when the store fails
     * @since 1.0.0
     */
    Outcome<AetherPersisted<AgentCredentialDto>> rotateCredential(UUID agentId, UUID credentialId, String label,
            String plaintextKey);

    /**
     * Lists every agent in any state with its roles, credentials, and server-recorded last seen time.
     *
     * @return entries ordered by name then id, or failure when a store cannot be read
     */
    ExceptionalResponse<List<AgentInventoryEntry>> inventory();
}
