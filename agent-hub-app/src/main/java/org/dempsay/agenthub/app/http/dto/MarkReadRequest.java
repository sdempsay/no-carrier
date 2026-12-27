package org.dempsay.agenthub.app.http.dto;

import java.util.List;

import com.google.gson.annotations.SerializedName;

/**
 * Request body for {@code POST /api/v1/agents/me/mark_read}.
 *
 * @param channel channel slug or UUID (required unless {@code all} is true or {@code messageIds} is supplied)
 * @param upTo optional message UUID or opaque cursor; omit to mark up to the channel's newest message
 * @param all when true and {@code channel} and {@code messageIds} are omitted, marks all accessible channels
 *     up to their newest messages
 * @param messageIds optional batch of up to 500 message ids to acknowledge across channels without advancing
 *     past unhandled unread messages (mutually exclusive with {@code channel}, {@code upTo}, and {@code all})
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record MarkReadRequest(
        @SerializedName("channel") String channel,
        @SerializedName("upTo") String upTo,
        @SerializedName("all") Boolean all,
        @SerializedName("messageIds") List<String> messageIds) {
}
