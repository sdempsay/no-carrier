package org.dempsay.agenthub.core.port;

import java.util.UUID;

/**
 * Decides, from current stored state, whether an agent may act on a channel right now.
 *
 * <p>Nothing here trusts a cached membership, a previously authenticated principal, or an agent's
 * wake list. Each call reloads the agent (lifecycle) and the channel (existence, deleted state,
 * visibility) and asks {@link AuthorizationPort}, so a change takes effect on the next operation.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface ChannelAccessPort {
    /**
     * Reports whether the agent may read a channel's messages now.
     *
     * <p>A deleted channel stays readable by callers who pass the visibility rules.
     *
     * @param agentId agent metadata id
     * @param channelId channel metadata id
     * @return true when the agent is active and the channel is readable by it
     */
    boolean canRead(UUID agentId, String channelId);

    /**
     * Reports whether the agent may post or reply to a channel now. A deleted or archived channel is frozen.
     *
     * @param agentId agent metadata id
     * @param channelId channel metadata id
     * @return true when the agent is active and may write to the live channel
     */
    boolean canPost(UUID agentId, String channelId);

    /**
     * Reports whether a wake about a channel may still be delivered to the agent.
     *
     * @param agentId agent metadata id
     * @param channelSlug slug of the channel the wake is about
     * @return true when the agent is active, the channel is neither deleted nor archived, and the agent may read it
     */
    boolean canBeWoken(UUID agentId, String channelSlug);
}
