package org.dempsay.agenthub.core.port;

/**
 * Cross-channel message search scoped to channels the calling agent can access.
 *
 * <p>Owns all query semantics: accessible-channel resolution, archive/summary/unread-suppression
 * rules, filters, newest-first {@code (createdAt, id)} ordering, and bounded cursor pagination
 * with exact {@code remaining} counts. Unread sweeps delegate here with {@code unread=true}.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public interface MessageSearchPort {

    /** Default page size when {@code limit} is omitted. */
    int DEFAULT_LIMIT = 50;

    /** Maximum page size accepted by search. */
    int MAX_LIMIT = 100;

    /** Failure code when {@code limit} is outside {@code 1..100}. */
    String VALIDATION_LIMIT = "VALIDATION_LIMIT";

    /** Failure code when {@code since} is not a valid ISO-8601 / RFC 3339 timestamp. */
    String VALIDATION_SINCE = "VALIDATION_SINCE";

    /** Failure code when {@code until} is not a valid ISO-8601 / RFC 3339 timestamp. */
    String VALIDATION_UNTIL = "VALIDATION_UNTIL";

    /** Failure code when {@code cursor} is malformed. */
    String VALIDATION_CURSOR = "VALIDATION_CURSOR";

    /** Failure code when {@code after} is malformed or names an unknown/inaccessible message. */
    String VALIDATION_AFTER = "VALIDATION_AFTER";

    /** Failure code when {@code thread} is not a valid UUID. */
    String VALIDATION_THREAD = "VALIDATION_THREAD";

    /** Failure code when underlying stores cannot be read. */
    String INTERNAL = "INTERNAL";

    /**
     * Searches messages across channels accessible to {@code principal}.
     *
     * @param principal authenticated calling agent
     * @param query search filters and pagination bounds
     * @return a bounded page on success, or a coded validation/internal failure
     */
    Outcome<MessageSearchPage> search(AuthPrincipal principal, MessageSearchQuery query);
}
