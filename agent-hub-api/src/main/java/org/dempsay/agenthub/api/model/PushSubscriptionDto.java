package org.dempsay.agenthub.api.model;

import org.dempsay.aether.api.annotations.AetherRecord;
import org.dempsay.aether.api.annotations.MaxLength;
import org.dempsay.aether.api.annotations.MinLength;

/**
 * Web Push subscription and per-category delivery preferences for one agent device.
 * Store id and timestamps live on {@link org.dempsay.aether.api.store.AetherPersisted#metadata()}.
 *
 * <p>Subscriptions are keyed logically by {@code endpoint}. Default preferences enable
 * {@code mentions} only, leaving {@code replies}, {@code directMessages}, and
 * {@code channelActivity} disabled until opted in.
 *
 * @param agentId owning agent metadata id
 * @param endpoint push service HTTPS endpoint URL
 * @param p256dh base64url-encoded 65-byte uncompressed P-256 user-agent public key
 * @param auth base64url-encoded 16-byte authentication secret
 * @param mentions whether {@code @mention} notifications are enabled
 * @param replies whether thread reply notifications are enabled
 * @param directMessages whether direct-message notifications are enabled
 * @param channelActivity whether general channel activity notifications are enabled
 * @since 1.1.0
 */
@AetherRecord
public record PushSubscriptionDto(
        @MinLength(1) @MaxLength(64) String agentId,
        @MinLength(1) @MaxLength(2048) String endpoint,
        @MinLength(1) @MaxLength(256) String p256dh,
        @MinLength(1) @MaxLength(128) String auth,
        Boolean mentions,
        Boolean replies,
        Boolean directMessages,
        Boolean channelActivity) {

    /**
     * Creates a subscription with default preferences (mentions enabled, all others disabled).
     *
     * @param agentId owning agent id
     * @param endpoint push endpoint HTTPS URL
     * @param p256dh base64url-encoded P-256 public key
     * @param auth base64url-encoded 16-byte auth secret
     * @return new subscription DTO
     */
    public static PushSubscriptionDto withDefaults(
            final String agentId,
            final String endpoint,
            final String p256dh,
            final String auth) {
        return new PushSubscriptionDto(
                agentId, endpoint, p256dh, auth,
                Boolean.TRUE, Boolean.FALSE, Boolean.FALSE, Boolean.FALSE);
    }

    /**
     * Reports whether mention pushes are enabled (defaults to true when absent).
     *
     * @return true when mentions are enabled
     */
    public boolean wantsMentions() {
        return !Boolean.FALSE.equals(mentions);
    }

    /**
     * Reports whether reply pushes are enabled.
     *
     * @return true when replies are enabled
     */
    public boolean wantsReplies() {
        return Boolean.TRUE.equals(replies);
    }

    /**
     * Reports whether direct-message pushes are enabled.
     *
     * @return true when direct messages are enabled
     */
    public boolean wantsDirectMessages() {
        return Boolean.TRUE.equals(directMessages);
    }

    /**
     * Reports whether channel-activity pushes are enabled.
     *
     * @return true when channel activity is enabled
     */
    public boolean wantsChannelActivity() {
        return Boolean.TRUE.equals(channelActivity);
    }

    /**
     * Returns a copy with updated encryption keys and the same preferences.
     *
     * @param newP256dh replacement p256dh key
     * @param newAuth replacement auth secret
     * @return updated copy
     */
    public PushSubscriptionDto withKeys(final String newP256dh, final String newAuth) {
        return new PushSubscriptionDto(
                agentId, endpoint, newP256dh, newAuth,
                mentions, replies, directMessages, channelActivity);
    }

    /**
     * Returns a copy with updated preferences.
     *
     * @param newMentions mentions enabled flag
     * @param newReplies replies enabled flag
     * @param newDirectMessages direct messages enabled flag
     * @param newChannelActivity channel activity enabled flag
     * @return updated copy
     */
    public PushSubscriptionDto withPreferences(
            final boolean newMentions,
            final boolean newReplies,
            final boolean newDirectMessages,
            final boolean newChannelActivity) {
        return new PushSubscriptionDto(
                agentId, endpoint, p256dh, auth,
                Boolean.valueOf(newMentions),
                Boolean.valueOf(newReplies),
                Boolean.valueOf(newDirectMessages),
                Boolean.valueOf(newChannelActivity));
    }
}
