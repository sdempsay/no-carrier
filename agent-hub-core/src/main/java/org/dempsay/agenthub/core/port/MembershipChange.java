package org.dempsay.agenthub.core.port;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelMembershipDto;

/**
 * The result of setting or revoking one membership.
 *
 * @param membership the membership as stored now
 * @param previousRole role held just before the change, or null when the agent was not an active member
 * @param created true when a new membership record was written
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record MembershipChange(
        AetherPersisted<ChannelMembershipDto> membership,
        String previousRole,
        boolean created) {
}
