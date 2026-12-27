package org.dempsay.agenthub.core.port;

/**
 * Filter and pagination parameters for cross-channel message search.
 *
 * <p>All filters are optional and combine with AND semantics.
 *
 * @param q optional whitespace-separated keywords; case-insensitive substring match against
 *     {@code body} and {@code headline} (every term must match; tombstones never match)
 * @param author optional author agent UUID or case-insensitive agent name; unknown authors yield
 *     an empty result
 * @param channel optional channel slug (current or renamed alias) or UUID; unknown or inaccessible
 *     channels yield an empty result without revealing existence
 * @param since optional inclusive ISO-8601 / RFC 3339 lower-bound timestamp ({@code createdAt >= since})
 * @param until optional exclusive ISO-8601 / RFC 3339 upper-bound timestamp ({@code createdAt < until})
 * @param unread when true, returns only messages unread for the calling agent using stored per-channel
 *     cursors (unless {@code after} overrides them), excluding summaries, {@code suppressUnread} live rows,
 *     and archived rows unless {@code includeArchived} is true
 * @param after optional exclusive lower bound (opaque cursor, message UUID in an accessible channel,
 *     or ISO-8601 / RFC 3339 timestamp); overrides stored per-channel cursors when {@code unread} is true
 * @param thread optional thread root message UUID; matches the root and every reply in that thread
 * @param includeArchived when true, includes archived messages from active accessible channels;
 *     channel summaries never appear
 * @param cursor optional opaque {@code nextCursor} from a previous search page; returns messages
 *     strictly older than this position
 * @param limit optional page size (1..100); null uses {@link MessageSearchPort#DEFAULT_LIMIT}
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public record MessageSearchQuery(
        String q,
        String author,
        String channel,
        String since,
        String until,
        boolean unread,
        String after,
        String thread,
        boolean includeArchived,
        String cursor,
        Integer limit) {

    /**
     * An unfiltered search query using defaults.
     *
     * @return empty query
     */
    public static MessageSearchQuery empty() {
        return new MessageSearchQuery(null, null, null, null, null, false, null, null, false, null, null);
    }

    /**
     * Unread-only search query used by unread sweeps and cursor pagination.
     *
     * @param after optional exclusive lower bound overriding stored per-channel cursors
     * @param includeArchived when true, archived messages are included
     * @param cursor optional pagination cursor for walking older unread pages
     * @param limit page size (1..100)
     * @return unread search query
     */
    public static MessageSearchQuery unread(final String after, final boolean includeArchived,
            final String cursor, final int limit) {
        return new MessageSearchQuery(null, null, null, null, null, true, after, null, includeArchived, cursor,
                Integer.valueOf(limit));
    }
}
