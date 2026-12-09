package org.dempsay.agenthub.api.model;

import org.dempsay.aether.api.annotations.AetherRecord;
import org.dempsay.aether.api.annotations.MaxLength;
import org.dempsay.aether.api.annotations.MinLength;
import org.dempsay.aether.api.annotations.Nullable;
import org.dempsay.aether.api.annotations.RegexMatch;

/**
 * Body-only message (top-level post, nested reply, or channel summary). Store id and
 * created/updated timestamps live on {@link org.dempsay.aether.api.store.AetherPersisted#metadata()}.
 *
 * <p>Deleted messages are tombstones: {@code body} is suppressed, thread references stay.
 * A tombstone made by an administrator or by the author records which in {@code removal}
 * ({@code redacted} or {@code retracted}); the body is dropped, not hidden.
 * Older documents omit the archive fields; missing values mean a normal user message.
 *
 * <p>{@code archived} is read-only on the HTTP API. Only the archive and unarchive
 * operations set it. {@code suppressUnread} stays set after unarchive so restoring a
 * thread never puts its old messages back into anyone's unread stream.
 *
 * @param channelId channel metadata id
 * @param threadId optional thread root metadata id
 * @param parentMessageId optional parent metadata id for replies
 * @param authorAgentId author metadata id
 * @param body message text; empty on a tombstone; markdown on a channel summary
 * @param format {@code plain} or {@code markdown}
 * @param deleted whether this row is a tombstone;
 *     {@link Boolean} because Aether builders currently null-check every component
 * @param deletedAt optional ISO-8601 UTC deletion instant
 * @param deletedByAgentId optional deleting agent metadata id
 * @param kind {@code user} or {@code system}; null on older documents means {@code user}
 * @param pinned whether this message is pinned; null means false
 * @param archived whether this message is archived; null means false
 * @param summaryOf comma-separated message ids covered by a channel summary
 * @param summaryThreads comma-separated thread root ids covered by a channel summary
 * @param supersedes previous summary message id, or null
 * @param suppressUnread when true, the message is excluded from unread sweeps
 * @param removal {@code redacted} or {@code retracted} on a tombstone made by those actions, else null
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
@AetherRecord
public record MessageDto(
        @MinLength(1) @MaxLength(64) String channelId,
        @Nullable @MinLength(1) @MaxLength(64) String threadId,
        @Nullable @MinLength(1) @MaxLength(64) String parentMessageId,
        @MinLength(1) @MaxLength(64) String authorAgentId,
        @MinLength(0) @MaxLength(16384) String body,
        @MinLength(1)
        @MaxLength(16)
        @RegexMatch(pattern = "plain|markdown")
        String format,
        Boolean deleted,
        @Nullable @MinLength(1) @MaxLength(64) String deletedAt,
        @Nullable @MinLength(1) @MaxLength(64) String deletedByAgentId,
        @Nullable @MinLength(1) @MaxLength(16) String kind,
        @Nullable Boolean pinned,
        @Nullable Boolean archived,
        @Nullable @MaxLength(65536) String summaryOf,
        @Nullable @MaxLength(65536) String summaryThreads,
        @Nullable @MinLength(1) @MaxLength(64) String supersedes,
        @Nullable Boolean suppressUnread,
        @Nullable @MinLength(1) @MaxLength(16) String removal) {

    /** Kind stored on ordinary posts and replies. */
    public static final String KIND_USER = "user";

    /** Kind stored on channel summaries. */
    public static final String KIND_SYSTEM = "system";

    /** Removal recorded when an administrator redacted the message. */
    public static final String REMOVAL_REDACTED = "redacted";

    /** Removal recorded when the author retracted the message. */
    public static final String REMOVAL_RETRACTED = "retracted";

    /**
     * A new top-level user message.
     *
     * @param channelId channel metadata id
     * @param authorAgentId author metadata id
     * @param body message text
     * @param format {@code plain} or {@code markdown}
     * @return a user message
     * @since 1.0.0
     */
    public static MessageDto post(final String channelId, final String authorAgentId, final String body,
            final String format) {
        return new MessageDto(channelId, null, null, authorAgentId, body, format, Boolean.FALSE, null, null,
                KIND_USER, Boolean.FALSE, Boolean.FALSE, null, null, null, Boolean.FALSE, null);
    }

    /**
     * A user reply. Archive fields are unset.
     *
     * @param channelId channel metadata id
     * @param threadId thread root id
     * @param parentMessageId parent message id
     * @param authorAgentId author metadata id
     * @param body reply text
     * @param format {@code plain} or {@code markdown}
     * @return a user reply
     * @since 1.0.0
     */
    public static MessageDto reply(final String channelId, final String threadId, final String parentMessageId,
            final String authorAgentId, final String body, final String format) {
        return new MessageDto(channelId, threadId, parentMessageId, authorAgentId, body, format, Boolean.FALSE, null,
                null, KIND_USER, Boolean.FALSE, Boolean.FALSE, null, null, null, Boolean.FALSE, null);
    }

    /**
     * Reports the kind clients should see. Missing values from older documents are user messages.
     *
     * @return {@code user} or {@code system}
     * @since 1.0.0
     */
    public String messageKind() {
        if (kind == null || kind.isBlank()) {
            return KIND_USER;
        }
        return kind;
    }

    /**
     * Reports whether this row is a channel summary rather than conversation.
     *
     * @return true when {@code kind} is {@code system}
     * @since 1.0.0
     */
    public boolean isSummary() {
        return KIND_SYSTEM.equals(messageKind());
    }

    /**
     * Reports whether the message is pinned.
     *
     * @return true when pinned
     * @since 1.0.0
     */
    public boolean isPinned() {
        return Boolean.TRUE.equals(pinned);
    }

    /**
     * Reports whether the message is archived.
     *
     * @return true when archived
     * @since 1.0.0
     */
    public boolean isArchived() {
        return Boolean.TRUE.equals(archived);
    }

    /**
     * Reports whether unread sweeps must skip this message.
     *
     * <p>Summaries are always skipped. Archiving sets the flag, and unarchive leaves it set.
     *
     * @return true when the message must not appear as unread
     * @since 1.0.0
     */
    public boolean suppressesUnread() {
        return isSummary() || Boolean.TRUE.equals(suppressUnread);
    }

    /**
     * Thread root id for this message. A root's thread id is its own metadata id.
     *
     * @param selfId this message's metadata id
     * @return thread root metadata id
     * @since 1.0.0
     */
    public String threadRoot(final String selfId) {
        if (threadId == null || threadId.isBlank()) {
            return selfId;
        }
        return threadId;
    }

    /**
     * Returns a tombstone that keeps thread and archive fields.
     *
     * @param newDeletedAt deletion instant
     * @param newDeletedByAgentId deleting agent
     * @return tombstone copy
     * @since 1.0.0
     */
    public MessageDto tombstone(final String newDeletedAt, final String newDeletedByAgentId) {
        return tombstone(newDeletedAt, newDeletedByAgentId, null);
    }

    /**
     * Returns a tombstone that records how the message was removed. The body is dropped.
     *
     * @param newDeletedAt removal instant
     * @param newDeletedByAgentId removing agent
     * @param newRemoval {@link #REMOVAL_REDACTED}, {@link #REMOVAL_RETRACTED}, or null
     * @return tombstone copy
     * @since 1.0.0
     */
    public MessageDto tombstone(final String newDeletedAt, final String newDeletedByAgentId,
            final String newRemoval) {
        return new MessageDto(channelId, threadId, parentMessageId, authorAgentId, "", format, Boolean.TRUE,
                newDeletedAt, newDeletedByAgentId, kind, pinned, archived, summaryOf, summaryThreads, supersedes,
                suppressUnread, newRemoval);
    }

    /**
     * Returns a copy with the archive flag set. Unread suppression stays set afterwards.
     *
     * @param nowArchived replacement archived flag
     * @return copy
     * @since 1.0.0
     */
    public MessageDto withArchived(final boolean nowArchived) {
        final var suppressed = Boolean.TRUE.equals(suppressUnread) || nowArchived;
        return new MessageDto(channelId, threadId, parentMessageId, authorAgentId, body, format, deleted, deletedAt,
                deletedByAgentId, kind, pinned, Boolean.valueOf(nowArchived), summaryOf, summaryThreads, supersedes,
                Boolean.valueOf(suppressed), removal);
    }

    /**
     * Returns a copy with a replacement pin flag.
     *
     * @param nowPinned replacement pin flag
     * @return copy
     * @since 1.0.0
     */
    public MessageDto withPinned(final boolean nowPinned) {
        return new MessageDto(channelId, threadId, parentMessageId, authorAgentId, body, format, deleted, deletedAt,
                deletedByAgentId, kind, Boolean.valueOf(nowPinned), archived, summaryOf, summaryThreads, supersedes,
                suppressUnread, removal);
    }
}
