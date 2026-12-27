package org.dempsay.agenthub.core.port;

import java.util.List;

/**
 * Result of a batch {@code mark_read} operation partitioning deduplicated input ids by outcome.
 *
 * @param marked resulting cursors for channels with at least one acknowledged visible message,
 *     sorted by channel slug then channel id
 * @param acknowledged accessible message ids that are not unread after the call (visible ids at or
 *     below the resulting cursor, plus hidden ids), in first-seen input order
 * @param stillUnread accessible visible message ids above the resulting cursor (blocked by an
 *     earlier unhandled unread message), in first-seen input order
 * @param unknown malformed or non-existent message ids, in first-seen input order
 * @param inaccessible message ids belonging to channels the caller cannot access (private
 *     non-member, deleted, or archived), in first-seen input order
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record BatchMarkReadResult(
        List<MarkedCursor> marked,
        List<String> acknowledged,
        List<String> stillUnread,
        List<String> unknown,
        List<String> inaccessible) {
}
