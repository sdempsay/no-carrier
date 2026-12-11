package org.dempsay.agenthub.app.http.dto;

import java.util.UUID;

import com.google.gson.annotations.SerializedName;

/**
 * A channel omitted from {@link ApiUnreadResponse#channels()} because even its oldest unread
 * message did not fit the serialized-size cap. Omitted channels are reported explicitly so a
 * truncated sweep is never mistaken for a caught-up one.
 *
 * @param channelId channel metadata id
 * @param slug channel slug
 * @param remaining exact number of unread messages in this channel; the channel was not sent at
 *        all, so this is its full unread debt, not a remainder beyond a page
 * @param remainingExact true when {@code remaining} was computed from the full per-channel scan
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public record ApiOmittedChannel(
        @SerializedName("channelId") UUID channelId,
        @SerializedName("slug") String slug,
        @SerializedName("remaining") int remaining,
        @SerializedName("remainingExact") boolean remainingExact) {
}
