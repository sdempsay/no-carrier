package org.dempsay.agenthub.app.http.dto;

import java.util.List;

import com.google.gson.annotations.SerializedName;

/**
 * Response body for batch {@code POST /api/v1/agents/me/mark_read} requests carrying {@code messageIds}.
 *
 * @param marked resulting cursors for channels with at least one acknowledged visible message
 * @param acknowledged accessible message ids not unread after the call, in first-seen input order
 * @param stillUnread accessible visible message ids blocked by an earlier unhandled unread message
 * @param unknown malformed or non-existent message ids
 * @param inaccessible message ids belonging to channels the caller cannot access
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record ApiBatchMarkReadResponse(
        @SerializedName("marked") List<ApiMarkedCursor> marked,
        @SerializedName("acknowledged") List<String> acknowledged,
        @SerializedName("stillUnread") List<String> stillUnread,
        @SerializedName("unknown") List<String> unknown,
        @SerializedName("inaccessible") List<String> inaccessible) {
}
