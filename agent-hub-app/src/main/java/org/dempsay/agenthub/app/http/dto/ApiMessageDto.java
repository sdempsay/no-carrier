package org.dempsay.agenthub.app.http.dto;

import com.google.gson.annotations.SerializedName;

import java.util.List;
import java.util.UUID;

/**
 * HTTP API representation of a message.
 *
 * @param removal {@code redacted} or {@code retracted} on a tombstone made by those actions, else null
 * @param cursor opaque pagination position for this message; pass it back as the
 *        {@code before} or {@code after} query parameter to resume reading around it
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record ApiMessageDto(
        @SerializedName("id") UUID id,
        @SerializedName("channelId") UUID channelId,
        @SerializedName("threadId") UUID threadId,
        @SerializedName("parentMessageId") UUID parentMessageId,
        @SerializedName("authorAgentId") UUID authorAgentId,
        @SerializedName("body") String body,
        @SerializedName("format") String format,
        @SerializedName("createdAt") String createdAt,
        @SerializedName("updatedAt") String updatedAt,
        @SerializedName("deleted") boolean deleted,
        @SerializedName("deletedAt") String deletedAt,
        @SerializedName("deletedByAgentId") UUID deletedByAgentId,
        @SerializedName("cursor") String cursor,
        @SerializedName("kind") String kind,
        @SerializedName("pinned") boolean pinned,
        @SerializedName("archived") boolean archived,
        @SerializedName("summaryOf") List<String> summaryOf,
        @SerializedName("supersedes") String supersedes,
        @SerializedName("removal") String removal) {
}