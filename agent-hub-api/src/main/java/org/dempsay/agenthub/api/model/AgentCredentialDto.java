package org.dempsay.agenthub.api.model;

import org.dempsay.aether.api.annotations.AetherRecord;
import org.dempsay.aether.api.annotations.MaxLength;
import org.dempsay.aether.api.annotations.MinLength;
import org.dempsay.aether.api.annotations.Nullable;
import org.dempsay.aether.api.annotations.RegexMatch;

/**
 * Body-only API-key credential. Only a salted hash is stored. Store id and
 * created timestamp live on {@link org.dempsay.aether.api.store.AetherPersisted#metadata()}.
 *
 * @param agentId owning agent metadata id
 * @param keyHash encoded algorithm/parameters/salt/hash; never plaintext
 * @param label operator-facing name for this key
 * @param lastUsedAt optional ISO-8601 UTC instant of last successful authentication
 * @param expiresAt optional ISO-8601 UTC expiry instant
 * @param revokedAt optional ISO-8601 UTC revocation instant
 * @param state {@code active}, {@code expired}, or {@code revoked}
 * @param current whether this is the agent's current credential. Normally that is the latest one issued, but
 *     for credentials stored before this flag existed the migration keeps the sole stamped credential when
 *     exactly one is stamped (even if a newer credential was issued after it), otherwise the latest stamped
 *     (by issued order), or the latest issued when none is stamped; {@link Boolean} because Aether builders
 *     currently null-check every component, and null because older documents omit it. Exactly one credential
 *     per agent is current: a plain revoke keeps it current and restorable, and rotation clears it on the
 *     old key forever
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
@AetherRecord
public record AgentCredentialDto(
        @MinLength(1) @MaxLength(64) String agentId,
        @MinLength(1) @MaxLength(512) String keyHash,
        @MinLength(1) @MaxLength(100) String label,
        @Nullable @MinLength(1) @MaxLength(64) String lastUsedAt,
        @Nullable @MinLength(1) @MaxLength(64) String expiresAt,
        @Nullable @MinLength(1) @MaxLength(64) String revokedAt,
        @MinLength(1)
        @MaxLength(16)
        @RegexMatch(pattern = "active|expired|revoked")
        String state,
        @Nullable Boolean current) {

    /**
     * Reports whether this is the agent's current credential.
     *
     * @return true when current; a missing value on an older document is not current until the startup
     *     migration stamps one credential per agent (the latest issued when none is stamped, the sole
     *     stamped one when exactly one is, otherwise the latest stamped)
     * @since 1.0.0
     */
    public boolean isCurrent() {
        return Boolean.TRUE.equals(current);
    }

    /**
     * Returns a copy with another current flag and a new state and revocation time. Nothing else changes.
     *
     * @param newState {@code active} or {@code revoked}
     * @param newRevokedAt revocation instant, or null when active again
     * @param newCurrent whether the copy is the agent's current credential
     * @return updated copy
     * @since 1.0.0
     */
    public AgentCredentialDto withState(final String newState, final String newRevokedAt,
            final boolean newCurrent) {
        return new AgentCredentialDto(agentId, keyHash, label, lastUsedAt, expiresAt, newRevokedAt, newState,
                newCurrent);
    }
}
