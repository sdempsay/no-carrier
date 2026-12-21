package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Credential lifecycle operations. Each agent has exactly one current credential, normally the latest one
 * issued; for credentials stored before the current flag existed, the migration (see
 * {@link #migrateCurrentKeys()}) always makes the latest issued credential current, normalizes every
 * other credential to non-current, and retires an older credential that is still active. Rotation
 * immediately revokes the selected old credential and makes the
 * replacement current; a plain revoke keeps the credential current, so it can be restored until it is
 * rotated away.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface CredentialServicePort {
    /**
     * Create an agent's initial credential, which becomes its current credential.
     *
     * <p>An agent that already has a current credential (in any state) or an active credential is refused:
     * minting a second live key would leave the agent with two. Replacement keys come from
     * {@link #rotate(UUID, AgentCredentialDto, String)}.
     *
     * @param agentId agent metadata id
     * @param dto credential data (excluding metadata)
     * @param plaintextKey the raw API key; hashed before persistence and never echoed back
     * @return new credential with metadata, or failure
     */
    ExceptionalResponse<AetherPersisted<AgentCredentialDto>> create(UUID agentId, AgentCredentialDto dto, String plaintextKey);

    /**
     * Rotate an existing credential. The old credential is immediately revoked.
     *
     * <p>Rotations of the same credential are serialized: only one succeeds. A later call finds the
     * credential already revoked and fails without creating another credential. A credential that is
     * missing, revoked, expired, or active but not the agent's current credential cannot be rotated; a
     * blank label on {@code dto} keeps the old label. If revoking the old credential fails after the
     * replacement was created, the replacement is withdrawn and that compensating write is verified.
     *
     * @param credentialId credential metadata id to rotate
     * @param dto new credential data (excluding metadata)
     * @param plaintextKey the raw API key; hashed before persistence and never echoed back
     * @return new credential with metadata, or failure when the old credential cannot be rotated
     */
    ExceptionalResponse<AetherPersisted<AgentCredentialDto>> rotate(UUID credentialId, AgentCredentialDto dto, String plaintextKey);

    /**
     * Revoke a credential. A plain revoke keeps the credential's current flag, so a revoked current
     * credential can be restored; only rotation clears it.
     *
     * @param credentialId credential metadata id
     * @param revokedAt ISO-8601 UTC revocation timestamp
     * @return updated credential with metadata, or failure
     */
    ExceptionalResponse<AetherPersisted<AgentCredentialDto>> revoke(UUID credentialId, String revokedAt);

    /**
     * Restore a revoked current credential. The same key authenticates again and the revocation time is
     * cleared.
     *
     * <p>Only the agent's current credential in revoked state can be restored, and only when no other
     * credential for the agent is active, so restoring never yields two active keys. A rotated-away
     * (non-current) credential is dead forever and fails here.
     *
     * @param credentialId credential metadata id
     * @return updated credential with metadata, or failure when it does not exist or cannot be restored
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<AgentCredentialDto>> restore(UUID credentialId);

    /**
     * Stamp the current flag on credentials stored before it existed.
     *
     * <p>Per agent: the latest issued credential always becomes current, whatever flags legacy data
     * carries; every other credential becomes non-current, and an older credential that is still active
     * is retired (revoked) so migration never leaves two credentials able to authenticate. Idempotent:
     * a second run changes nothing.
     *
     * @return the number of credentials changed, or failure when a store cannot be read
     *     or written
     * @since 1.0.0
     */
    ExceptionalResponse<Integer> migrateCurrentKeys();

    /**
     * Get a credential by id.
     *
     * @param credentialId credential metadata id
     * @return credential with metadata, or failure when it does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<AgentCredentialDto>> get(UUID credentialId);

    /**
     * List every credential in any state.
     *
     * @return all credentials with metadata
     * @since 1.0.0
     */
    ExceptionalResponse<List<AetherPersisted<AgentCredentialDto>>> list();
}
