package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;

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
}
