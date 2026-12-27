package org.dempsay.agenthub.core.port;

/**
 * Classification of a push notification triggered by a stored message.
 *
 * <p>Precedence is {@link #MENTION} &gt; {@link #DIRECT_MESSAGE} &gt; {@link #REPLY}
 * &gt; {@link #CHANNEL_ACTIVITY}. Each recipient receives at most one push per message.
 *
 * @since 1.1.0
 */
public enum PushKind {
    /** The recipient was {@code @mentioned} in the message body. */
    MENTION("mention"),
    /** The message was posted in a direct-message channel with the recipient. */
    DIRECT_MESSAGE("directMessage"),
    /** The message replies to a message or thread the recipient authored or participated in. */
    REPLY("reply"),
    /** General message activity in a channel where the recipient is an active member. */
    CHANNEL_ACTIVITY("channelActivity");

    private final String wireValue;

    PushKind(final String wireValue) {
        this.wireValue = wireValue;
    }

    /**
     * Wire value carried in the generic push payload JSON.
     *
     * @return JSON string value for {@code kind}
     */
    public String wireValue() {
        return wireValue;
    }
}
