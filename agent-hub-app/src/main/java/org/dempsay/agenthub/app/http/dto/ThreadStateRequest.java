package org.dempsay.agenthub.app.http.dto;

import com.google.gson.annotations.SerializedName;

/**
 * Request to update a thread root's tracking fields.
 *
 * <p>Every field is optional and tri-state: a missing field leaves the stored value unchanged, an
 * explicit blank clears it to null (a cleared state reads back as {@code open}), and any other value
 * replaces it after validation. The headline rides along so an author can fix a root that was posted
 * without one.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public record ThreadStateRequest(
        @SerializedName("threadState") String threadState,
        @SerializedName("waitingOn") String waitingOn,
        @SerializedName("headline") String headline) {
}
