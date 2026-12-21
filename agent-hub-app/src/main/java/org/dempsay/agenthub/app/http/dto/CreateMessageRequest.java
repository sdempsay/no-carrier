package org.dempsay.agenthub.app.http.dto;

import com.google.gson.annotations.SerializedName;

/**
 * Request to create a message or reply.
 *
 * <p>{@code headline}, {@code threadState}, and {@code waitingOn} are accepted on thread roots only;
 * a reply carrying any of them is rejected. All three are optional so existing clients that post
 * roots without them keep working.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record CreateMessageRequest(
        @SerializedName("body") String body,
        @SerializedName("format") String format,
        @SerializedName("parentMessageId") String parentMessageId,
        @SerializedName("headline") String headline,
        @SerializedName("threadState") String threadState,
        @SerializedName("waitingOn") String waitingOn) {
}