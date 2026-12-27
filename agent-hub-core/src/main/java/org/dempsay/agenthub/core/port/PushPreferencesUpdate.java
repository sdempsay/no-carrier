package org.dempsay.agenthub.core.port;

/**
 * Partial or full update to push notification preferences. Null components leave the
 * corresponding setting unchanged (or fall back to {@link PushPreferences#DEFAULTS} on create).
 *
 * @param mentions optional mentions flag
 * @param replies optional replies flag
 * @param directMessages optional direct-messages flag
 * @param channelActivity optional channel-activity flag
 * @since 1.1.0
 */
public record PushPreferencesUpdate(
        Boolean mentions,
        Boolean replies,
        Boolean directMessages,
        Boolean channelActivity) {

    /**
     * Reports whether at least one preference field is specified.
     *
     * @return true when at least one field is non-null
     */
    public boolean hasAny() {
        return mentions != null || replies != null || directMessages != null || channelActivity != null;
    }

    /**
     * Applies non-null fields on top of a baseline set of preferences.
     *
     * @param baseline existing preferences or defaults
     * @return merged preferences
     */
    public PushPreferences applyTo(final PushPreferences baseline) {
        final var base = baseline == null ? PushPreferences.DEFAULTS : baseline;
        return new PushPreferences(
                mentions != null ? mentions.booleanValue() : base.mentions(),
                replies != null ? replies.booleanValue() : base.replies(),
                directMessages != null ? directMessages.booleanValue() : base.directMessages(),
                channelActivity != null ? channelActivity.booleanValue() : base.channelActivity());
    }
}
