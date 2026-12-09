package org.dempsay.agenthub.core.service;

import java.util.Objects;
import java.util.UUID;

import org.dempsay.agenthub.core.BoardCapabilities;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.AuthorizationPort;
import org.dempsay.agenthub.core.port.ChannelMembershipPort;

/**
 * Default hybrid authorization service.
 * - Admins can do everything
 * - Authenticated agents can read the agent directory and read/post to public channels
 * - Private channels are open to administrators and to active members of the channel
 * - Active owners of a channel, and administrators, manage its members
 * - Agents can update their own status
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public class AuthorizationService implements AuthorizationPort {
    private final ChannelMembershipPort memberships;

    /**
     * Creates a service that knows no memberships, so a private channel is administrator-only.
     */
    public AuthorizationService() {
        this(null);
    }

    /**
     * Creates a service that grants private-channel access to active members.
     *
     * @param memberships membership lookup, or null for none
     */
    public AuthorizationService(final ChannelMembershipPort memberships) {
        this.memberships = memberships;
    }

    @Override
    public boolean canManageAgents(final AuthPrincipal principal) {
        return principal.isAdmin();
    }

    @Override
    public boolean canReadAgentDirectory(final AuthPrincipal principal) {
        return Objects.nonNull(principal);
    }

    @Override
    public boolean canManageCredentials(final AuthPrincipal principal) {
        return principal.isAdmin();
    }

    @Override
    public boolean canManageChannels(final AuthPrincipal principal) {
        return principal.isAdmin();
    }

    @Override
    public boolean canAccessChannel(final AuthPrincipal principal, final String channelId, final boolean isPublic) {
        return principal.isAdmin() || isPublic || isMember(principal, channelId);
    }

    @Override
    public boolean canPostToChannel(final AuthPrincipal principal, final String channelId, final boolean isPublic) {
        return principal.isAdmin() || isPublic || isMember(principal, channelId);
    }

    @Override
    public boolean canManageMembers(final AuthPrincipal principal, final String channelId) {
        if (principal.isAdmin()) {
            return true;
        }
        return Objects.nonNull(memberships)
                && memberships.hasRole(channelId, principal.agentId().toString(), ChannelMembershipPort.OWNER);
    }

    @Override
    public boolean canUpdateOwnStatus(final AuthPrincipal principal, final UUID agentId) {
        return principal.agentId().equals(agentId);
    }

    @Override
    public boolean canVerifyCapabilities(final AuthPrincipal principal) {
        return principal.isAdmin();
    }

    @Override
    public boolean canConfigureWake(final AuthPrincipal principal) {
        return principal.isAdmin() || canManageChannels(principal);
    }

    @Override
    public boolean hasArchiveGrant(final AuthPrincipal principal, final String storedCapabilities) {
        return Objects.nonNull(principal) && BoardCapabilities.has(storedCapabilities, BoardCapabilities.ARCHIVE);
    }

    private boolean isMember(final AuthPrincipal principal, final String channelId) {
        return Objects.nonNull(memberships) && memberships.isActiveMember(channelId, principal.agentId().toString());
    }
}
