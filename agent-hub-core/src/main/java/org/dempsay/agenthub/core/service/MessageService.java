package org.dempsay.agenthub.core.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.api.model.MessageDtoStore;
import org.dempsay.agenthub.core.WakeRules;
import org.dempsay.agenthub.core.port.MessagePort;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.core.port.PostedMessage;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Default message service using Aether stores.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public class MessageService implements MessagePort {
    private static final String NOT_FOUND = "NOT_FOUND";
    private static final String FORBIDDEN = "FORBIDDEN";
    private static final String CONFLICT = "CONFLICT";
    private static final String INTERNAL = "INTERNAL";

    private final IndexedMessageAccess access;
    private final NotificationPort notifications;

    /**
     * Creates a message service with its own in-memory visibility index.
     *
     * <p>Production wiring passes a shared {@link IndexedMessageAccess} so reads, unread,
     * and archive operations use one index.
     *
     * @param store message store
     * @param notifications wake-up sink
     */
    public MessageService(final MessageDtoStore store, final NotificationPort notifications) {
        this(new IndexedMessageAccess(store, new MemoryMessageVisibilityIndex()), notifications);
    }

    /**
     * Creates a message service over a shared index.
     *
     * @param access indexed message access
     * @param notifications wake-up sink
     * @since 1.0.0
     */
    public MessageService(final IndexedMessageAccess access, final NotificationPort notifications) {
        this.access = access;
        this.notifications = notifications;
    }

    @Override
    public ExceptionalResponse<AetherPersisted<MessageDto>> create(final MessageDto dto) {
        final var created = access.exclusive(() -> createLocked(dto));
        notifyIfConversation(created);
        return created;
    }

    /**
     * Stores a message and updates the visibility index. The caller holds {@link IndexedMessageAccess#exclusive}.
     *
     * <p>The ready marker is cleared and restored inside that same hold, so a concurrent read
     * cannot observe a missing marker and rebuild the index. Wake notification happens after the
     * lock is released.
     *
     * @param dto message to store
     * @return the stored message, or failure
     */
    private ExceptionalResponse<AetherPersisted<MessageDto>> createLocked(final MessageDto dto) {
        if (access.beginWrite().wasError()) {
            return ExceptionalResponse.failure();
        }
        final var response = access.store().create(e -> { }, AetherPrincipal.system(), dto);
        if (response.wasError() || access.observeWrite(response.response()).wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(response.response());
    }

    @Override
    public ExceptionalResponse<AetherPersisted<MessageDto>> reply(final MessageDto dto) {
        final var created = access.exclusive(() -> replyLocked(dto));
        notifyIfConversation(created);
        return created;
    }

    private ExceptionalResponse<AetherPersisted<MessageDto>> replyLocked(final MessageDto dto) {
        if (dto.parentMessageId() == null || dto.parentMessageId().isBlank()) {
            return ExceptionalResponse.failure();
        }

        final var parent = access.read(dto.parentMessageId());
        if (parent.wasError()) {
            return ExceptionalResponse.failure();
        }

        final var parentMessage = parent.response().resource();
        if (!dto.channelId().equals(parentMessage.channelId())) {
            return ExceptionalResponse.failure();
        }
        if (parentMessage.isArchived() || parentMessage.isSummary()) {
            return ExceptionalResponse.failure();
        }
        final String threadId;
        if (parentMessage.threadId() == null || parentMessage.threadId().isBlank()) {
            threadId = dto.parentMessageId();
        } else {
            threadId = parentMessage.threadId();
        }
        if (!threadId.equals(parent.response().metadata().id())) {
            final var root = access.read(threadId);
            if (root.wasError() || !dto.channelId().equals(root.response().resource().channelId())
                    || root.response().resource().isArchived()) {
                return ExceptionalResponse.failure();
            }
        }

        final var replyDto = MessageDto.reply(dto.channelId(), threadId, dto.parentMessageId(), dto.authorAgentId(),
                dto.body(), dto.format());

        return createLocked(replyDto);
    }

    private void notifyIfConversation(final ExceptionalResponse<AetherPersisted<MessageDto>> created) {
        if (created.wasNoError() && !created.response().resource().isSummary()) {
            notifyPosted(created.response());
        }
    }

    /**
     * Tells listeners about a stored message. Listeners must not throw; the message is already stored.
     *
     * <p>Called only after the visibility lock is released. A wake looks up agents and may page messages.
     */
    private void notifyPosted(final AetherPersisted<MessageDto> persisted) {
        final var message = persisted.resource();
        final var deleted = Boolean.TRUE.equals(message.deleted());
        notifications.notifyMessagePosted(new PostedMessage(
                persisted.metadata().id(),
                message.channelId(),
                message.threadId(),
                message.parentMessageId(),
                message.authorAgentId(),
                deleted,
                deleted ? java.util.Set.of() : WakeRules.extractMentions(message.body())));
    }

    @Override
    public ExceptionalResponse<AetherPersisted<MessageDto>> get(final UUID messageId) {
        return access.read(messageId.toString());
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<MessageDto>>> list(final String channelId, final int limit,
            final String before, final String after) {
        return list(channelId, limit, before, after, false);
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<MessageDto>>> list(final String channelId, final int limit,
            final String before, final String after, final boolean includeArchived) {
        final var decodedBefore = ExceptionalSupplier.of(() -> MessageCursor.decodeOptional(before)).execute();
        if (decodedBefore.wasError()) {
            return ExceptionalResponse.failure();
        }
        final MessageCursor beforeCursor = decodedBefore.response().orElse(null);

        final AfterBound afterBound;
        if (Objects.nonNull(after) && !after.isBlank()) {
            final var parsedAfter = AfterBound.parse(after, this::get, channelId);
            if (parsedAfter.wasError()) {
                return ExceptionalResponse.failure();
            }
            afterBound = parsedAfter.response();
        } else {
            afterBound = null;
        }

        final var response = access.load(channelId, includeArchived);
        if (!response.wasNoError()) {
            return ExceptionalResponse.failure();
        }

        final List<AetherPersisted<MessageDto>> messages = new ArrayList<>(response.response());

        // Sort by (createdAt, id) descending - newest first
        messages.sort(Comparator
            .comparing((AetherPersisted<MessageDto> m) -> m.metadata().createdAt())
            .thenComparing((AetherPersisted<MessageDto> m) -> m.metadata().id())
            .reversed());

        // Cursor filtering is exclusive and compares the full (createdAt, id) position, so a
        // group of messages sharing a timestamp can never be skipped or repeated.
        if (Objects.nonNull(beforeCursor)) {
            messages.removeIf(m -> !MessageCursor.of(m.metadata().createdAt(), m.metadata().id()).isOlderThan(beforeCursor));
        }
        if (Objects.nonNull(afterBound)) {
            messages.removeIf(m -> !afterBound.matches(m.metadata().createdAt(), m.metadata().id()));
        }

        // Apply limit. For forward (`after`-only) pagination, keep newest-first wire order
        // but slice the oldest `effectiveLimit` unread messages so advancing to batch[0].cursor
        // never silently skips messages when more than `limit` are unread.
        final int effectiveLimit = Math.min(limit > 0 ? limit : 50, 100);
        if (Objects.nonNull(afterBound) && Objects.isNull(beforeCursor) && messages.size() > effectiveLimit) {
            return ExceptionalResponse.success(List.copyOf(
                    messages.subList(messages.size() - effectiveLimit, messages.size())));
        }
        return ExceptionalResponse.success(messages.stream()
            .limit(effectiveLimit)
            .collect(Collectors.toList()));
    }

    @Override
    public ExceptionalResponse<AetherPersisted<MessageDto>> delete(final UUID messageId, final String deletedByAgentId,
            final String deletedAt) {
        final var response = access.read(messageId.toString());
        if (!response.wasNoError()) {
            return ExceptionalResponse.failure();
        }

        final var updated = response.response().resource().tombstone(deletedAt, deletedByAgentId);
        final var updateResponse = access.store().update(e -> { }, AetherPrincipal.system(), messageId.toString(),
                updated, response.response().metadata().version(), UpdateOptions.defaults());
        if (updateResponse.wasError() || access.observeWrite(updateResponse.response()).wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(updateResponse.response());
    }

    @Override
    public Outcome<AetherPersisted<MessageDto>> redact(final UUID messageId, final String redactedByAgentId,
            final String redactedAt) {
        final var removed = access.exclusive(() -> remove(messageId, null, redactedByAgentId, redactedAt,
                MessageDto.REMOVAL_REDACTED));
        if (removed.succeeded()) {
            // After the lock, like a post: listeners learn the tombstone so live readers can
            // replace the body they already hold instead of waiting for a fresh read.
            notifyPosted(removed.value());
        }
        return removed;
    }

    @Override
    public Outcome<AetherPersisted<MessageDto>> retract(final UUID messageId, final String authorAgentId,
            final String retractedAt) {
        final var removed = access.exclusive(() -> remove(messageId, authorAgentId, authorAgentId, retractedAt,
                MessageDto.REMOVAL_RETRACTED));
        if (removed.succeeded()) {
            notifyPosted(removed.value());
        }
        return removed;
    }

    private Outcome<AetherPersisted<MessageDto>> remove(final UUID messageId, final String requiredAuthorId,
            final String removedByAgentId, final String removedAt, final String removal) {
        final var found = access.read(messageId.toString());
        if (found.wasError()) {
            return Outcome.fail(NOT_FOUND, "Message not found");
        }
        final var message = found.response().resource();
        if (Objects.nonNull(requiredAuthorId) && !requiredAuthorId.equals(message.authorAgentId())) {
            return Outcome.fail(FORBIDDEN, "Only the author can retract a message");
        }
        if (Boolean.TRUE.equals(message.deleted())) {
            return Outcome.fail(CONFLICT, "The message has already been removed");
        }
        if (access.beginWrite().wasError()) {
            return Outcome.fail(INTERNAL, "Failed to remove message");
        }
        final var updated = access.store().update((final var e) -> { }, AetherPrincipal.system(),
                messageId.toString(), message.tombstone(removedAt, removedByAgentId, removal), found.response().metadata().version(),
                UpdateOptions.defaults());
        if (updated.wasError() || access.observeWrite(updated.response()).wasError()) {
            return Outcome.fail(INTERNAL, "Failed to remove message");
        }
        return Outcome.ok(updated.response());
    }
}
