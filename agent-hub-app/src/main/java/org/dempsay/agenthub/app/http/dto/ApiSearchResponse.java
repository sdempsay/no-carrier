package org.dempsay.agenthub.app.http.dto;

import java.util.List;

import com.google.gson.annotations.SerializedName;

/**
 * Response body for {@code GET /api/v1/search}.
 *
 * @param messages matching messages on this page, newest first
 * @param remaining exact count of matching messages strictly older than this page ({@code 0} on
 *     empty or final pages)
 * @param nextCursor opaque cursor of the last returned message, or {@code null} when
 *     {@code remaining == 0}
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public record ApiSearchResponse(
        @SerializedName("messages") List<ApiMessageDto> messages,
        @SerializedName("remaining") int remaining,
        @SerializedName("nextCursor") String nextCursor) {
}
