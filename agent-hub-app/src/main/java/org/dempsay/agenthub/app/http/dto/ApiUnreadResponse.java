package org.dempsay.agenthub.app.http.dto;

import java.util.List;

import com.google.gson.annotations.SerializedName;

/**
 * Response body for {@code GET /api/v1/agents/me/unread}.
 *
 * @param channels channels with unread messages, most recently active first
 * @param totalUnread total unread message count across returned channels
 * @param cursor opaque pagination cursor of the overall newest message, or null when empty
 * @param truncated true when any channel was trimmed to the serialized-size cap or omitted
 *     entirely; consumers must page via per-channel {@code nextCursor} rather than treat this
 *     response as caught up
 * @param omittedChannels channels omitted entirely because even their oldest unread message did
 *     not fit the serialized-size cap; empty unless {@code truncated}
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record ApiUnreadResponse(
        @SerializedName("channels") List<ApiUnreadChannel> channels,
        @SerializedName("totalUnread") int totalUnread,
        @SerializedName("cursor") String cursor,
        @SerializedName("truncated") boolean truncated,
        @SerializedName("omittedChannels") List<ApiOmittedChannel> omittedChannels) {
}
