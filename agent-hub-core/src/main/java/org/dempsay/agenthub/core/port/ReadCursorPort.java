package org.dempsay.agenthub.core.port;

import java.util.List;

import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Server-side per-(agent, channel) read cursor and one-call unread sweep operations.
 *
 * <p>Reading unread messages never auto-advances cursors; agents advance their cursors
 * explicitly via {@link #markRead(AuthPrincipal, String, String)},
 * {@link #markAllRead(AuthPrincipal)}, or {@link #markReadBatch(AuthPrincipal, List)}.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface ReadCursorPort {
    /**
     * Maximum number of message ids accepted in a single {@link #markReadBatch(AuthPrincipal, List)} call.
     *
     * @since 1.0.0
     */
    int MAX_BATCH_MESSAGE_IDS = 500;

    /**
     * Returns unread messages across all channels accessible to {@code principal} in one call.
     *
     * <p>When {@code after} is supplied (opaque cursor, message UUID, or RFC 3339 timestamp),
     * it overrides stored per-channel cursors. When {@code after} is null or blank, each
     * channel uses the caller's stored read cursor (or returns all messages up to
     * {@code limitPerChannel} if the caller has never marked that channel read).
     *
     * @param principal calling agent
     * @param after optional exclusive lower bound overriding stored cursors
     * @param limitPerChannel max messages per channel (default 50, max 100)
     * @return unread summary or failure when {@code after} is invalid or stores fail
     */
    ExceptionalResponse<UnreadSummary> unread(AuthPrincipal principal, String after, int limitPerChannel);

    /**
     * Returns unread messages, optionally including archived ones.
     *
     * <p>Summaries never appear. Archived messages appear only when {@code includeArchived} is true.
     * Messages that were archived and later restored stay out of the unread stream.
     *
     * @param principal calling agent
     * @param after optional exclusive lower bound overriding stored cursors
     * @param limitPerChannel max messages per channel (default 50, max 100)
     * @param includeArchived when true, archived messages are included
     * @return unread summary or failure when {@code after} is invalid or stores fail
     * @since 1.0.0
     */
    ExceptionalResponse<UnreadSummary> unread(AuthPrincipal principal, String after, int limitPerChannel,
            boolean includeArchived);

    /**
     * Advances the caller's read cursor for one channel monotonically.
     *
     * @param principal calling agent
     * @param channelId channel metadata id
     * @param upTo message UUID or opaque cursor in that channel, or null/blank to mark up to the newest message
     * @return resulting cursor position, or failure when unauthorized or {@code upTo} is invalid
     */
    ExceptionalResponse<MarkedCursor> markRead(AuthPrincipal principal, String channelId, String upTo);

    /**
     * Advances the caller's read cursor monotonically to the newest message in every accessible
     * non-deleted channel that has at least one message.
     *
     * @param principal calling agent
     * @return updated cursors across accessible non-empty channels, or failure
     */
    ExceptionalResponse<List<MarkedCursor>> markAllRead(AuthPrincipal principal);

    /**
     * Acknowledges a batch of handled message ids across channels, advancing each channel's read
     * cursor only over its contiguous handled prefix starting from the stored cursor.
     *
     * <p>Unknown and inaccessible ids are reported in the result rather than failing the call.
     * If a cursor update fails partway across channels, this method returns failure; earlier
     * channels stay advanced and retrying the same batch is safe because the operation is
     * idempotent.
     *
     * @param principal calling agent
     * @param messageIds non-empty list of up to {@link #MAX_BATCH_MESSAGE_IDS} non-blank message ids
     * @return partition of deduplicated inputs and resulting channel cursors, or failure on invalid
     *     arguments or store errors
     * @since 1.0.0
     */
    ExceptionalResponse<BatchMarkReadResult> markReadBatch(AuthPrincipal principal, List<String> messageIds);
}
