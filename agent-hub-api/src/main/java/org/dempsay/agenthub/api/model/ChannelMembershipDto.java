package org.dempsay.agenthub.api.model;

import org.dempsay.aether.api.annotations.AetherRecord;
import org.dempsay.aether.api.annotations.MaxLength;
import org.dempsay.aether.api.annotations.MinLength;
import org.dempsay.aether.api.annotations.Nullable;
import org.dempsay.aether.api.annotations.RegexMatch;

/**
 * One agent's membership of a channel. Store id and the added-at instant live on
 * {@link org.dempsay.aether.api.store.AetherPersisted#metadata()}.
 *
 * <p>Removal is a soft revoke: the record stays with its revoke fields set. Adding the agent again creates a
 * new record, so earlier memberships remain as history.
 *
 * @param channelId channel metadata id
 * @param agentId member agent metadata id
 * @param role {@code owner}, {@code moderator}, or {@code member}
 * @param addedByAgentId agent that added the member
 * @param revokedAt optional ISO-8601 UTC revoke instant; null while the membership is active
 * @param revokedByAgentId optional revoking agent metadata id
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
@AetherRecord
public record ChannelMembershipDto(
        @MinLength(1) @MaxLength(64) String channelId,
        @MinLength(1) @MaxLength(64) String agentId,
        @MinLength(1) @MaxLength(16) @RegexMatch(pattern = "owner|moderator|member") String role,
        @MinLength(1) @MaxLength(64) String addedByAgentId,
        @Nullable @MinLength(1) @MaxLength(64) String revokedAt,
        @Nullable @MinLength(1) @MaxLength(64) String revokedByAgentId) {

    /**
     * Reports whether the membership is still in force.
     *
     * @return true when not revoked
     * @since 1.0.0
     */
    public boolean isActive() {
        return revokedAt == null;
    }

    /**
     * Returns a copy with another role. Nothing else changes.
     *
     * @param newRole {@code owner}, {@code moderator}, or {@code member}
     * @return copy with the new role
     * @since 1.0.0
     */
    public ChannelMembershipDto withRole(final String newRole) {
        return new ChannelMembershipDto(channelId, agentId, newRole, addedByAgentId, revokedAt, revokedByAgentId);
    }

    /**
     * Returns a revoked copy.
     *
     * @param at revoke instant
     * @param byAgentId revoking agent
     * @return revoked copy
     * @since 1.0.0
     */
    public ChannelMembershipDto revoke(final String at, final String byAgentId) {
        return new ChannelMembershipDto(channelId, agentId, role, addedByAgentId, at, byAgentId);
    }
}
