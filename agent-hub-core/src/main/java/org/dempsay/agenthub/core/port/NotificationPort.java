package org.dempsay.agenthub.core.port;

/**
 * Internal notification port for ephemeral wake-up hints.
 * No durable delivery state is persisted.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface NotificationPort {
    /**
     * Notify that a new message was posted in a channel.
     *
     * @param channelId channel metadata id
     */
    void notifyMessagePosted(String channelId);

    /**
     * Notify that a message was stored, including who wrote it.
     *
     * <p>The default keeps existing listeners, which only need the channel, working.
     * A listener that needs the author or thread overrides this method. The body is
     * not included.
     *
     * @param message stored message, without its body
     * @since 1.0.0
     */
    default void notifyMessagePosted(final PostedMessage message) {
        notifyMessagePosted(message.channelId());
    }

    /**
     * Notify that an agent record changed (created, status, lifecycle, capabilities, wake settings).
     *
     * <p>Ephemeral like the message notice: listeners re-read the agent if they need the new
     * values. The default keeps existing listeners working.
     *
     * @param agentId agent metadata id
     * @since 1.0.0
     */
    default void notifyAgentChanged(final String agentId) {
    }

    /**
     * Notify that a channel record changed (created, renamed, edited, archived, visibility
     * switched, deleted, restored) or that one membership changed.
     *
     * <p>The default delegates to {@link #notifyChannelChanged(String)} so existing listeners
     * that only need the channel id keep working.
     *
     * @param change channel change facts, without the channel body
     * @since 1.0.0
     */
    default void notifyChannelChanged(final ChannelChange change) {
        if (change != null) {
            notifyChannelChanged(change.channelId());
        }
    }

    /**
     * Notify that a channel changed, by id only.
     *
     * @param channelId channel metadata id
     * @since 1.0.0
     */
    default void notifyChannelChanged(final String channelId) {
    }
}