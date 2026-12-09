package org.dempsay.agenthub.core.port;

import java.util.UUID;

/**
 * Authorization decisions for core operations.
 * Hybrid model: admins have full access; authenticated agents have limited access.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface AuthorizationPort {
    /**
     * Check if principal can manage agents (create, update lifecycle, delete).
     */
    boolean canManageAgents(AuthPrincipal principal);

    /**
     * Check if principal can read the agent directory (names, status, kind, identity).
     *
     * <p>Every authenticated agent may read the directory so a message author can be
     * shown by name. Creating agents, rotating credentials, and lifecycle changes stay
     * behind {@link #canManageAgents(AuthPrincipal)}.
     *
     * @param principal authenticated caller
     * @return true when the caller may list agents and resolve an agent by id
     * @since 1.0.0
     */
    boolean canReadAgentDirectory(AuthPrincipal principal);

    /**
     * Check if principal can manage credentials (create, rotate, revoke).
     */
    boolean canManageCredentials(AuthPrincipal principal);

    /**
     * Check if principal can manage channels (create, update, delete).
     */
    boolean canManageChannels(AuthPrincipal principal);

    /**
     * Check if principal can see a channel and read its messages.
     *
     * <p>Admins always pass. Authenticated agents pass for public channels, and for a private
     * channel they actively belong to.
     *
     * @param principal authenticated caller
     * @param channelId target channel
     * @param isPublic whether the channel visibility is {@code public}
     * @return true when the caller may read the channel
     */
    boolean canAccessChannel(AuthPrincipal principal, String channelId, boolean isPublic);

    /**
     * Check if principal can post messages to a channel.
     *
     * <p>Read access and write access are decided by the same rule so that a caller can
     * never post into a channel it is unable to read.
     *
     * @param principal authenticated caller
     * @param channelId target channel
     * @param isPublic whether the channel visibility is {@code public}
     * @return true when the caller may post to the channel
     */
    boolean canPostToChannel(AuthPrincipal principal, String channelId, boolean isPublic);

    /**
     * Check if principal can list, add, change, and remove the members of a channel.
     *
     * <p>True for an administrator, and for an agent that is an active {@code owner} of the channel.
     *
     * @param principal authenticated caller
     * @param channelId target channel
     * @return true when the caller may manage the channel's members
     * @since 1.0.0
     */
    boolean canManageMembers(AuthPrincipal principal, String channelId);

    /**
     * Check if principal can update their own declared status.
     */
    boolean canUpdateOwnStatus(AuthPrincipal principal, UUID agentId);

    /**
     * Check if principal can verify capabilities (admin only initially).
     */
    boolean canVerifyCapabilities(AuthPrincipal principal);

    /**
     * Check if the principal may set or clear wake settings and the wake delay.
     *
     * <p>True for an administrator, and for a principal that can manage channels.
     * Those are the same set of callers today.
     *
     * @param principal authenticated caller
     * @return true when the caller may change wake configuration
     * @since 1.0.0
     */
    boolean canConfigureWake(AuthPrincipal principal);

    /**
     * Whether {@code storedCapabilities} grants archive.
     *
     * <p>This is an authorization grant stored on the agent. It is not a descriptive
     * capability claim; those claims do not authorize board operations.
     *
     * @param principal caller
     * @param storedCapabilities comma-separated grants from the agent record, or null
     * @return true when the archive grant is present
     * @since 1.0.0
     */
    boolean hasArchiveGrant(AuthPrincipal principal, String storedCapabilities);
}