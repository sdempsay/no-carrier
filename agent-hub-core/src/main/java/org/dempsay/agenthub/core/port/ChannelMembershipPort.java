package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelMembershipDto;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Channel membership: who belongs to a channel, and in which role.
 *
 * <p>A membership is soft-revoked rather than deleted, and adding an agent again writes a new record, so
 * earlier memberships stay as history. Every lookup reads the store, so a change applies to the next call.
 * Authorization to change memberships is decided by {@link AuthorizationPort}, not here.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface ChannelMembershipPort {
    /** Role: may manage the channel's members. */
    String OWNER = "owner";

    /** Role: a member with a moderator label. It carries no extra rights yet. */
    String MODERATOR = "moderator";

    /** Role: an ordinary member. */
    String MEMBER = "member";

    /**
     * Reports whether the agent has an active membership of the channel.
     *
     * @param channelId channel metadata id
     * @param agentId agent metadata id
     * @return true when an unrevoked membership exists
     */
    boolean isActiveMember(String channelId, String agentId);

    /**
     * Reports whether the agent is an active member holding {@code role}.
     *
     * @param channelId channel metadata id
     * @param agentId agent metadata id
     * @param role {@code owner}, {@code moderator}, or {@code member}
     * @return true when an unrevoked membership with that role exists
     */
    boolean hasRole(String channelId, String agentId, String role);

    /**
     * Adds an agent, or changes the role of an agent that is already an active member.
     *
     * <p>Failure codes: {@code VALIDATION} for an unknown role, {@code INTERNAL} when the store fails.
     *
     * @param channelId channel metadata id
     * @param agentId agent to add or change
     * @param role requested role
     * @param actorAgentId agent making the change
     * @return the change, with {@code previousRole} equal to {@code role} when nothing needed to change
     */
    Outcome<MembershipChange> setRole(String channelId, UUID agentId, String role, String actorAgentId);

    /**
     * Soft-revokes an agent's active membership.
     *
     * <p>Failure codes: {@code NOT_FOUND} when the agent is not an active member, {@code INTERNAL} when the
     * store fails.
     *
     * @param channelId channel metadata id
     * @param agentId agent to remove
     * @param actorAgentId agent making the change
     * @return the revoked membership, with its former role as {@code previousRole}
     */
    Outcome<MembershipChange> remove(String channelId, UUID agentId, String actorAgentId);

    /**
     * Lists a channel's memberships, oldest first.
     *
     * @param channelId channel metadata id
     * @param includeRevoked true to include revoked memberships as history
     * @return memberships, or failure when the store cannot be read
     */
    ExceptionalResponse<List<AetherPersisted<ChannelMembershipDto>>> list(String channelId, boolean includeRevoked);
}
