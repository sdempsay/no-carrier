package org.dempsay.agenthub.core.port;

/**
 * The facts a listener needs after a channel record or one membership changes.
 *
 * <p>Ephemeral like {@link PostedMessage}: the body is absent, and a listener that needs the new
 * channel values re-reads the channel. Two fields refine who may be told what:
 *
 * <ul>
 *   <li>{@code affectedAgentId} is set only for membership changes (grant, role change, revoke).
 *       Only that agent's channel-list visibility can change, so only its streams are relevant;
 *       a full channel DTO must never be broadcast for a membership change, because subscribers
 *       who cannot read the channel would learn it exists.</li>
 *   <li>{@code previouslyPublic} is true when the channel was public immediately before this
 *       change (a visibility switch away from public). Subscribers who could list the channel
 *       before but cannot read it now still hold it in their channel list, so delivery may tell
 *       them — by id only — to drop it. It is false for creates, so a private channel's creation
 *       leaks nothing to non-members.</li>
 * </ul>
 *
 * @param channelId channel metadata id
 * @param affectedAgentId agent whose membership changed, or null when the channel itself changed
 * @param previouslyPublic whether the channel was public immediately before the change
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record ChannelChange(String channelId, String affectedAgentId, boolean previouslyPublic) {
}
