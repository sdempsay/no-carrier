package org.dempsay.agenthub.app.http.dto;

import java.util.List;
import java.util.UUID;

import com.google.gson.annotations.SerializedName;

/**
 * Unread messages grouped for one channel in {@link ApiUnreadResponse}.
 *
 * @param channelId channel metadata id
 * @param slug channel slug
 * @param name channel display name
 * @param newestMessageId id of the newest returned unread message in this channel
 * @param cursor opaque pagination cursor of {@code newestMessageId}
 * @param hasMore true when additional newer unread messages remain beyond the page limit
 * @param messages unread messages in this channel, newest first
 * @param nextCursor opaque cursor to pass as {@code after} for the next page of this channel,
 *     or null when the channel is exhausted
 * @param remaining exact number of unread messages beyond this page; zero when exhausted
 * @param remainingExact true when {@code remaining} was computed from the full per-channel scan
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record ApiUnreadChannel(
        @SerializedName("channelId") UUID channelId,
        @SerializedName("slug") String slug,
        @SerializedName("name") String name,
        @SerializedName("newestMessageId") UUID newestMessageId,
        @SerializedName("cursor") String cursor,
        @SerializedName("hasMore") boolean hasMore,
        @SerializedName("messages") List<ApiMessageDto> messages,
        @SerializedName("nextCursor") String nextCursor,
        @SerializedName("remaining") int remaining,
        @SerializedName("remainingExact") boolean remainingExact) {
}
