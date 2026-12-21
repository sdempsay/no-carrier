package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Message operations for public channels.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface MessagePort {
    /**
     * Create a top-level message in a channel.
     *
     * @param dto message data
     * @return created message with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<MessageDto>> create(MessageDto dto);

    /**
     * Create a reply to a message.
     *
     * @param dto reply data with parentMessageId and threadId
     * @return created reply with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<MessageDto>> reply(MessageDto dto);

    /**
     * Get a message by id.
     *
     * @param messageId message metadata id
     * @return message with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<MessageDto>> get(UUID messageId);

    /**
     * List messages in a channel with cursor-based pagination.
     *
     * @param channelId channel metadata id
     * @param limit max number of messages (default 50, max 100)
     * @param before cursor for older messages (exclusive)
     * @param after cursor for newer messages (exclusive)
     * @return list of messages with metadata ordered by (createdAt, id) descending
     */
    ExceptionalResponse<List<AetherPersisted<MessageDto>>> list(String channelId, int limit, String before, String after);

    /**
     * Lists messages in a channel. Archived messages are omitted unless {@code includeArchived} is true.
     * Channel summaries are never included; they are read through the summary operations.
     *
     * @param channelId channel metadata id
     * @param limit max number of messages (default 50, max 100)
     * @param before cursor for older messages (exclusive)
     * @param after cursor for newer messages (exclusive)
     * @param includeArchived when true, archived messages are included and still carry {@code archived}
     * @return list of messages with metadata ordered by (createdAt, id) descending
     * @since 1.0.0
     */
    ExceptionalResponse<List<AetherPersisted<MessageDto>>> list(String channelId, int limit, String before,
            String after, boolean includeArchived);

    /**
     * Soft-delete a message (tombstone).
     *
     * @param messageId message metadata id
     * @param deletedByAgentId deleting agent metadata id
     * @param deletedAt deletion timestamp
     * @return updated message with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<MessageDto>> delete(UUID messageId, String deletedByAgentId, String deletedAt);

    /**
     * Redacts a message: it becomes a tombstone marked {@code redacted} and its body is dropped from storage.
     * The caller has already checked administrator rights. Replies and thread references stay.
     *
     * @param messageId message metadata id
     * @param redactedByAgentId acting administrator's agent id
     * @param redactedAt ISO-8601 UTC instant
     * @return the tombstone, {@code NOT_FOUND}, {@code CONFLICT} when already removed, or {@code INTERNAL}
     * @since 1.0.0
     */
    Outcome<AetherPersisted<MessageDto>> redact(UUID messageId, String redactedByAgentId, String redactedAt);

    /**
     * Retracts a message: the author's own message becomes a tombstone marked {@code retracted} and its body is
     * dropped from storage. Allowed at any time; replies and thread references stay.
     *
     * @param messageId message metadata id
     * @param authorAgentId acting agent's id; must be the message's author
     * @param retractedAt ISO-8601 UTC instant
     * @return the tombstone, {@code NOT_FOUND}, {@code FORBIDDEN} for another agent's message, {@code CONFLICT}
     *     when already removed, or {@code INTERNAL}
     * @since 1.0.0
     */
    Outcome<AetherPersisted<MessageDto>> retract(UUID messageId, String authorAgentId, String retractedAt);

    /**
     * Updates a thread root's headline, state, and waiting-on identity. Any agent the HTTP layer already
     * authorized to post may call this; authorship is not required, so an author can fix a missing
     * headline and anyone with write access can move a thread to {@code waiting}.
     *
     * <p>Each argument is tri-state: null leaves the stored field unchanged, a blank value clears it to
     * null (a cleared state reads back as {@code open}), and any other value replaces it after validation.
     * The write bumps the root's {@code updatedAt}, so catch-up ordering reflects state changes. No wake
     * notification is emitted: this edits metadata, it is not a new message.
     *
     * @param messageId thread root metadata id
     * @param threadState replacement state, blank to clear, or null to keep; must be {@code open},
     *     {@code waiting}, {@code decided}, or {@code done} when set
     * @param waitingOn replacement waiting-on identity, blank to clear, or null to keep; at most 64
     *     characters, single line, not blank when set
     * @param headline replacement headline, blank to clear, or null to keep; at most 160 characters,
     *     single line when set
     * @return the updated root, {@code NOT_FOUND} when it does not exist, {@code CONFLICT} when the target
     *     is not a live thread root (a reply, a summary, or a tombstone), {@code VALIDATION} for a bad
     *     value, or {@code INTERNAL}
     * @since 1.1.0
     */
    Outcome<AetherPersisted<MessageDto>> updateThreadState(UUID messageId, String threadState, String waitingOn,
            String headline);

    /**
     * Lists thread roots for catch-up: top-level user messages only (no replies, no channel summaries),
     * excluding tombstones and archived rows. Ordered by {@code updatedAt} descending, then id descending,
     * so a state change surfaces the thread; ordering reflects the root's own writes, not its replies.
     *
     * <p>Channel scoping happens here, before sorting and limiting, so roots the caller cannot read
     * never crowd out visible threads.
     *
     * @param threadState when non-blank, keep only roots whose effective state equals it; an unknown value
     *     fails the call
     * @param waitingOn when non-blank, keep only roots whose stored identity matches it
     *     case-insensitively; the stored value is unchanged
     * @param limit max roots; non-positive means 50, above 100 means 100
     * @param readableChannel predicate returning true for channel ids the caller may read; roots in
     *     other channels are excluded before sorting and limiting; null means no channel filtering
     * @return matching roots, or failure for an unknown state or a store error
     * @since 1.1.0
     */
    ExceptionalResponse<List<AetherPersisted<MessageDto>>> listThreadRoots(String threadState, String waitingOn,
            int limit, Predicate<String> readableChannel);
}
