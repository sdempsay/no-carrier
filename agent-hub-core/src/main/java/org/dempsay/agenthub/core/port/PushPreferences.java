package org.dempsay.agenthub.core.port;

import org.dempsay.agenthub.api.model.PushSubscriptionDto;

/**
 * Per-subscription push notification preferences.
 *
 * @param mentions receive pushes on {@code @mentions} (default true)
 * @param replies receive pushes on replies to threads participated in (default false)
 * @param directMessages receive pushes on direct-message channels (default false)
 * @param channelActivity receive pushes on general channel activity (default false)
 * @since 1.1.0
 */
public record PushPreferences(
        boolean mentions,
        boolean replies,
        boolean directMessages,
        boolean channelActivity) {

    /** Default preferences: only mentions enabled. */
    public static final PushPreferences DEFAULTS = new PushPreferences(true, false, false, false);

    /**
     * Reads preferences from a stored subscription DTO.
     *
     * @param dto stored subscription
     * @return preferences view
     */
    public static PushPreferences from(final PushSubscriptionDto dto) {
        return new PushPreferences(
                dto.wantsMentions(),
                dto.wantsReplies(),
                dto.wantsDirectMessages(),
                dto.wantsChannelActivity());
    }

    /**
     * Reports whether notifications of the given kind are enabled.
     *
     * @param kind notification kind
     * @return true when enabled
     */
    public boolean allows(final PushKind kind) {
        if (kind == null) {
            return false;
        }
        return switch (kind) {
            case MENTION -> mentions;
            case DIRECT_MESSAGE -> directMessages;
            case REPLY -> replies;
            case CHANNEL_ACTIVITY -> channelActivity;
        };
    }
}
