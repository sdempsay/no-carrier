package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Administrator operations that suspend, revoke, and restore agents and credentials, and the inventory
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
     * Revokes a credential, or restores a revoked one.
     *
     * @param agentId agent that must own the credential
     * @param credentialId credential metadata id
     * @param state {@code revoked} or {@code active}
     * @return the updated credential; {@code VALIDATION} for any other target; {@code NOT_FOUND} when the
     *     credential does not exist or belongs to another agent; {@code CONFLICT} when it is already in that
     *     state, is not restorable, or is the last active credential of the last active administrator
     */
    Outcome<AetherPersisted<AgentCredentialDto>> setCredentialState(UUID agentId, UUID credentialId, String state);

    /**
     * Lists every agent in any state with its roles, credentials, and server-recorded last seen time.
     *
     * @return entries ordered by name then id, or failure when a store cannot be read
     */
    ExceptionalResponse<List<AgentInventoryEntry>> inventory();
}
