package org.dempsay.agenthub.core.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.api.model.ReadCursorDto;
import org.dempsay.agenthub.api.model.ReadCursorDtoStore;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.AuthorizationPort;
import org.dempsay.agenthub.core.port.BatchMarkReadResult;
import org.dempsay.agenthub.core.port.ChannelPort;
import org.dempsay.agenthub.core.port.MarkedCursor;
import org.dempsay.agenthub.core.port.ReadCursorPort;
import org.dempsay.agenthub.core.port.UnreadChannel;
import org.dempsay.agenthub.core.port.UnreadSummary;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Aether-backed implementation of per-(agent, channel) read cursors and one-call unread sweeps.
 *
 * <p>Reads the message store once per unread sweep rather than once per channel, never
 * mutates stored cursors on read, and serializes cursor writes per {@code (agentId, channelId)}
 * so concurrent {@code mark_read} calls never create duplicate cursor records.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class ReadCursorService implements ReadCursorPort {
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 100;
    private static final int WRITE_RETRY_LIMIT = 5;
    private static final String PUBLIC_VISIBILITY = "public";
    private static final Comparator<AetherPersisted<MessageDto>> OLDEST_FIRST = Comparator
            .comparing((AetherPersisted<MessageDto> m) -> m.metadata().createdAt())
            .thenComparing((AetherPersisted<MessageDto> m) -> m.metadata().id());
    private static final Comparator<AetherPersisted<MessageDto>> NEWEST_FIRST = OLDEST_FIRST.reversed();
    private static final Comparator<AetherPersisted<ChannelDto>> CHANNEL_BY_SLUG_AND_ID = Comparator
            .comparing((AetherPersisted<ChannelDto> c) -> c.resource().slug())
            .thenComparing(c -> c.metadata().id());

    private final ReadCursorDtoStore cursors;
    private final IndexedMessageAccess messages;
    private final ChannelPort channels;
    private final AuthorizationPort authorization;
    private final ConcurrentHashMap<String, Object> writeLocks = new ConcurrentHashMap<>();

    /**
     * Creates the read-cursor service.
     *
     * @param cursors read cursor store
     * @param messages indexed message access; archived rows are not opened unless requested
     * @param channels channel port
     * @param authorization authorization port
     */
    public ReadCursorService(
            final ReadCursorDtoStore cursors,
            final IndexedMessageAccess messages,
            final ChannelPort channels,
            final AuthorizationPort authorization) {
        this.cursors = cursors;
        this.messages = messages;
        this.channels = channels;
        this.authorization = authorization;
    }

    @Override
    public ExceptionalResponse<UnreadSummary> unread(final AuthPrincipal principal, final String after,
            final int limitPerChannel) {
        return unread(principal, after, limitPerChannel, false);
    }

    @Override
    public ExceptionalResponse<UnreadSummary> unread(final AuthPrincipal principal, final String after,
            final int limitPerChannel, final boolean includeArchived) {
        if (Objects.isNull(principal)) {
            return ExceptionalResponse.failure();
        }
        final var accessible = accessibleChannels(principal);
        if (accessible.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var accessibleIds = new HashSet<String>();
        for (final var channel : accessible.response()) {
            accessibleIds.add(channel.metadata().id());
        }

        final AfterBound explicitAfter;
        if (Objects.nonNull(after) && !after.isBlank()) {
            final var parsed = AfterBound.parse(after, id -> readAccessibleMessage(id, accessibleIds), null);
            if (parsed.wasError()) {
                return ExceptionalResponse.failure();
            }
            explicitAfter = parsed.response();
        } else {
            explicitAfter = null;
        }

        final Map<String, MessageCursor> storedCursors;
        if (Objects.isNull(explicitAfter)) {
            final var loaded = loadAgentCursors(principal.agentId().toString());
            if (loaded.wasError()) {
                return ExceptionalResponse.failure();
            }
            storedCursors = loaded.response();
        } else {
            storedCursors = Map.of();
        }

        final int effectiveLimit = Math.min(limitPerChannel > 0 ? limitPerChannel : DEFAULT_LIMIT, MAX_LIMIT);

        final var unreadChannels = new ArrayList<UnreadChannel>();
        for (final var channel : accessible.response()) {
            final var channelId = channel.metadata().id();
            final var loadedMessages = messages.load(channelId, includeArchived);
            if (loadedMessages.wasError()) {
                return ExceptionalResponse.failure();
            }
            final var list = new ArrayList<>(loadedMessages.response());
            list.removeIf(message -> hiddenFromUnread(message.resource(), includeArchived));
            if (list.isEmpty()) {
                continue;
            }
            list.sort(NEWEST_FIRST);
            filterUnread(list, explicitAfter, storedCursors.get(channelId));
            if (list.isEmpty()) {
                continue;
            }
            final boolean hasMore = list.size() > effectiveLimit;
            // Slice the oldest `effectiveLimit` unread messages (keeping newest-first wire order)
            // so advancing the cursor to `newestMessageId` never skips older unread messages.
            final var capped = hasMore
                    ? List.copyOf(list.subList(list.size() - effectiveLimit, list.size()))
                    : List.copyOf(list);
            final var newest = capped.get(0);
            final var newestCursor = MessageCursor.of(newest.metadata().createdAt(), newest.metadata().id()).encode();
            unreadChannels.add(new UnreadChannel(channel, capped, newest.metadata().id(), newestCursor, hasMore));
        }

        unreadChannels.sort(Comparator.comparing(
                (UnreadChannel entry) -> MessageCursor.of(
                        entry.messages().get(0).metadata().createdAt(),
                        entry.messages().get(0).metadata().id()))
                .reversed());

        int totalUnread = 0;
        for (final var entry : unreadChannels) {
            totalUnread += entry.messages().size();
        }
        final String overallCursor = unreadChannels.isEmpty() ? null : unreadChannels.get(0).newestCursor();
        return ExceptionalResponse.success(new UnreadSummary(List.copyOf(unreadChannels), totalUnread, overallCursor));
    }

    @Override
    public ExceptionalResponse<MarkedCursor> markRead(final AuthPrincipal principal, final String channelId,
            final String upTo) {
        if (Objects.isNull(principal) || Objects.isNull(channelId) || channelId.isBlank()) {
            return ExceptionalResponse.failure();
        }
        final var parsedChannelId = ExceptionalSupplier.of(() -> UUID.fromString(channelId)).execute();
        if (parsedChannelId.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var foundChannel = channels.get(parsedChannelId.response());
        if (foundChannel.wasError() || Boolean.TRUE.equals(foundChannel.response().resource().deleted())) {
            return ExceptionalResponse.failure();
        }
        final var channel = foundChannel.response();
        if (!canAccess(principal, channel)) {
            return ExceptionalResponse.failure();
        }

        final var target = resolveMarkTarget(channelId, upTo);
        if (target.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var resolved = target.response();
        if (resolved.preserve()) {
            return storedCursor(principal.agentId().toString(), channelId, channel.resource().slug());
        }
        if (Objects.isNull(resolved.cursor())) {
            return ExceptionalResponse.success(new MarkedCursor(channelId, channel.resource().slug(), null, null));
        }

        return upsertCursor(principal.agentId().toString(), channelId, channel.resource().slug(), resolved.cursor());
    }

    @Override
    public ExceptionalResponse<List<MarkedCursor>> markAllRead(final AuthPrincipal principal) {
        if (Objects.isNull(principal)) {
            return ExceptionalResponse.failure();
        }
        final var accessible = accessibleChannels(principal);
        if (accessible.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var marked = new ArrayList<MarkedCursor>();
        final var agentId = principal.agentId().toString();
        for (final var channel : accessible.response()) {
            final var channelId = channel.metadata().id();
            final var loadedMessages = messages.load(channelId, false);
            if (loadedMessages.wasError()) {
                return ExceptionalResponse.failure();
            }
            final var list = new ArrayList<>(loadedMessages.response());
            list.removeIf(message -> hiddenFromUnread(message.resource(), false));
            if (list.isEmpty()) {
                continue;
            }
            list.sort(NEWEST_FIRST);
            final var newest = list.get(0);
            final var cursor = MessageCursor.of(newest.metadata().createdAt(), newest.metadata().id());
            final var saved = upsertCursor(agentId, channelId, channel.resource().slug(), cursor);
            if (saved.wasError()) {
                return ExceptionalResponse.failure();
            }
            marked.add(saved.response());
        }
        return ExceptionalResponse.success(List.copyOf(marked));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Channels are processed in slug then id order. If a cursor upsert fails partway across
     * channels, failure is returned; earlier channels remain advanced and a retry is safe because
     * the operation is idempotent.
     */
    @Override
    public ExceptionalResponse<BatchMarkReadResult> markReadBatch(final AuthPrincipal principal,
            final List<String> messageIds) {
        if (Objects.isNull(principal) || Objects.isNull(messageIds)
                || messageIds.isEmpty() || messageIds.size() > MAX_BATCH_MESSAGE_IDS) {
            return ExceptionalResponse.failure();
        }
        final var normalized = normalizeBatchIds(messageIds);
        if (Objects.isNull(normalized)) {
            return ExceptionalResponse.failure();
        }

        final var accessible = accessibleChannels(principal);
        if (accessible.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var accessibleById = new HashMap<String, AetherPersisted<ChannelDto>>();
        for (final var channel : accessible.response()) {
            accessibleById.put(channel.metadata().id(), channel);
        }

        final var agentId = principal.agentId().toString();
        final var storedCursors = loadAgentCursors(agentId);
        if (storedCursors.wasError()) {
            return ExceptionalResponse.failure();
        }

        final var outcomes = new HashMap<String, BatchOutcome>();
        final var visibleByChannel = new HashMap<String, List<AetherPersisted<MessageDto>>>();
        classifyBatchInputs(normalized, accessibleById, outcomes, visibleByChannel);

        final var channelsToProcess = new ArrayList<AetherPersisted<ChannelDto>>();
        for (final var channelId : visibleByChannel.keySet()) {
            channelsToProcess.add(accessibleById.get(channelId));
        }
        channelsToProcess.sort(CHANNEL_BY_SLUG_AND_ID);

        final var marked = new ArrayList<MarkedCursor>();
        for (final var channel : channelsToProcess) {
            final var channelId = channel.metadata().id();
            final var processed = processChannelBatch(
                    agentId, channel, visibleByChannel.get(channelId),
                    storedCursors.response().get(channelId), outcomes);
            if (processed.wasError()) {
                return ExceptionalResponse.failure();
            }
            processed.response().ifPresent(marked::add);
        }

        return ExceptionalResponse.success(buildBatchResult(normalized.ordered(), outcomes, marked));
    }

    private static NormalizedBatchIds normalizeBatchIds(final List<String> messageIds) {
        final var ordered = new LinkedHashSet<String>();
        final var validUuids = new HashSet<String>();
        for (final var raw : messageIds) {
            if (Objects.isNull(raw) || raw.isBlank()) {
                return null;
            }
            final var trimmed = raw.trim();
            final var parsed = ExceptionalSupplier.of(() -> UUID.fromString(trimmed)).execute();
            if (parsed.wasNoError()) {
                final var canonical = parsed.response().toString();
                ordered.add(canonical);
                validUuids.add(canonical);
            } else {
                ordered.add(trimmed);
            }
        }
        return new NormalizedBatchIds(List.copyOf(ordered), validUuids);
    }

    private void classifyBatchInputs(
            final NormalizedBatchIds normalized,
            final Map<String, AetherPersisted<ChannelDto>> accessibleById,
            final Map<String, BatchOutcome> outcomes,
            final Map<String, List<AetherPersisted<MessageDto>>> visibleByChannel) {
        for (final var id : normalized.ordered()) {
            if (!normalized.validUuids().contains(id)) {
                outcomes.put(id, BatchOutcome.UNKNOWN);
                continue;
            }
            final var read = messages.read(id);
            if (read.wasError()) {
                outcomes.put(id, BatchOutcome.UNKNOWN);
                continue;
            }
            final var persisted = read.response();
            final var channelId = persisted.resource().channelId();
            if (!accessibleById.containsKey(channelId)) {
                outcomes.put(id, BatchOutcome.INACCESSIBLE);
                continue;
            }
            if (hiddenFromUnread(persisted.resource(), false)) {
                outcomes.put(id, BatchOutcome.ACKNOWLEDGED);
                continue;
            }
            visibleByChannel.computeIfAbsent(channelId, key -> new ArrayList<>()).add(persisted);
        }
    }

    private ExceptionalResponse<Optional<MarkedCursor>> processChannelBatch(
            final String agentId,
            final AetherPersisted<ChannelDto> channel,
            final List<AetherPersisted<MessageDto>> batchVisible,
            final MessageCursor priorCursor,
            final Map<String, BatchOutcome> outcomes) {
        final var channelId = channel.metadata().id();
        final var loaded = messages.load(channelId, false);
        if (loaded.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var visibleMessages = new ArrayList<>(loaded.response());
        visibleMessages.removeIf(message -> hiddenFromUnread(message.resource(), false));
        visibleMessages.sort(OLDEST_FIRST);

        final var batchIds = new HashSet<String>();
        for (final var item : batchVisible) {
            batchIds.add(item.metadata().id());
        }

        final var advancedTo = findContiguousPrefixEnd(visibleMessages, priorCursor, batchIds);
        final MessageCursor resultingCursor;
        final MarkedCursor markedCursor;
        if (Objects.nonNull(advancedTo)) {
            final var saved = upsertCursor(agentId, channelId, channel.resource().slug(), advancedTo);
            if (saved.wasError()) {
                return ExceptionalResponse.failure();
            }
            markedCursor = saved.response();
            final var decoded = ExceptionalSupplier.of(() -> MessageCursor.decode(markedCursor.cursor())).execute();
            resultingCursor = decoded.wasNoError() ? decoded.response() : advancedTo;
        } else {
            resultingCursor = priorCursor;
            markedCursor = Objects.isNull(priorCursor)
                    ? null
                    : new MarkedCursor(channelId, channel.resource().slug(), priorCursor.id(), priorCursor.encode());
        }

        boolean hasAcknowledgedVisible = false;
        for (final var item : batchVisible) {
            final var msgCursor = MessageCursor.of(item.metadata().createdAt(), item.metadata().id());
            if (Objects.nonNull(resultingCursor) && !msgCursor.isNewerThan(resultingCursor)) {
                outcomes.put(item.metadata().id(), BatchOutcome.ACKNOWLEDGED);
                hasAcknowledgedVisible = true;
            } else {
                outcomes.put(item.metadata().id(), BatchOutcome.STILL_UNREAD);
            }
        }
        if (hasAcknowledgedVisible && Objects.nonNull(markedCursor)) {
            return ExceptionalResponse.success(Optional.of(markedCursor));
        }
        return ExceptionalResponse.success(Optional.empty());
    }

    private static MessageCursor findContiguousPrefixEnd(
            final List<AetherPersisted<MessageDto>> visibleMessages,
            final MessageCursor priorCursor,
            final Set<String> batchIds) {
        MessageCursor advancedTo = null;
        for (final var msg : visibleMessages) {
            final var msgCursor = MessageCursor.of(msg.metadata().createdAt(), msg.metadata().id());
            if (Objects.nonNull(priorCursor) && !msgCursor.isNewerThan(priorCursor)) {
                continue;
            }
            if (batchIds.contains(msg.metadata().id())) {
                advancedTo = msgCursor;
            } else {
                break;
            }
        }
        return advancedTo;
    }

    private static BatchMarkReadResult buildBatchResult(
            final List<String> orderedIds,
            final Map<String, BatchOutcome> outcomes,
            final List<MarkedCursor> marked) {
        final var acknowledged = new ArrayList<String>();
        final var stillUnread = new ArrayList<String>();
        final var unknown = new ArrayList<String>();
        final var inaccessible = new ArrayList<String>();
        for (final var id : orderedIds) {
            switch (outcomes.get(id)) {
                case ACKNOWLEDGED -> acknowledged.add(id);
                case STILL_UNREAD -> stillUnread.add(id);
                case UNKNOWN -> unknown.add(id);
                case INACCESSIBLE -> inaccessible.add(id);
                default -> throw new IllegalStateException("Unclassified batch id: " + id);
            }
        }
        return new BatchMarkReadResult(
                List.copyOf(marked),
                List.copyOf(acknowledged),
                List.copyOf(stillUnread),
                List.copyOf(unknown),
                List.copyOf(inaccessible));
    }

    private ExceptionalResponse<List<AetherPersisted<ChannelDto>>> accessibleChannels(final AuthPrincipal principal) {
        final var active = channels.listActive();
        if (active.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var allowed = new ArrayList<AetherPersisted<ChannelDto>>();
        for (final var channel : active.response()) {
            if (canAccess(principal, channel)) {
                allowed.add(channel);
            }
        }
        return ExceptionalResponse.success(allowed);
    }

    private boolean canAccess(final AuthPrincipal principal, final AetherPersisted<ChannelDto> channel) {
        return authorization.canAccessChannel(
                principal, channel.metadata().id(), PUBLIC_VISIBILITY.equals(channel.resource().visibility()));
    }

    private ExceptionalResponse<AetherPersisted<MessageDto>> readAccessibleMessage(
            final UUID messageId, final Set<String> accessibleChannelIds) {
        final var read = messages.read(messageId.toString());
        if (read.wasError() || !accessibleChannelIds.contains(read.response().resource().channelId())) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(read.response());
    }

    private ExceptionalResponse<ResolvedMark> resolveMarkTarget(final String channelId, final String upTo) {
        if (Objects.isNull(upTo) || upTo.isBlank()) {
            final var loaded = messages.load(channelId, false);
            if (loaded.wasError()) {
                return ExceptionalResponse.failure();
            }
            AetherPersisted<MessageDto> newest = null;
            for (final var item : loaded.response()) {
                if (hiddenFromUnread(item.resource(), false)) {
                    continue;
                }
                if (Objects.isNull(newest) || NEWEST_FIRST.compare(item, newest) < 0) {
                    newest = item;
                }
            }
            if (Objects.isNull(newest)) {
                return ExceptionalResponse.success(ResolvedMark.none());
            }
            return ExceptionalResponse.success(ResolvedMark.of(
                    MessageCursor.of(newest.metadata().createdAt(), newest.metadata().id())));
        }

        final var trimmed = upTo.trim();
        final var asUuid = ExceptionalSupplier.of(() -> UUID.fromString(trimmed)).execute();
        if (asUuid.wasNoError()) {
            final var found = messages.read(asUuid.response().toString());
            if (found.wasError() || !channelId.equals(found.response().resource().channelId())) {
                return ExceptionalResponse.failure();
            }
            if (isCursorNoOp(found.response().resource())) {
                return ExceptionalResponse.success(ResolvedMark.preserved());
            }
            final var persisted = found.response();
            return ExceptionalResponse.success(ResolvedMark.of(
                    MessageCursor.of(persisted.metadata().createdAt(), persisted.metadata().id())));
        }

        final var asCursor = ExceptionalSupplier.of(() -> MessageCursor.decode(trimmed)).execute();
        if (asCursor.wasNoError()) {
            final var decoded = asCursor.response();
            final var found = messages.read(decoded.id());
            if (found.wasError() || !channelId.equals(found.response().resource().channelId())) {
                return ExceptionalResponse.failure();
            }
            if (isCursorNoOp(found.response().resource())) {
                return ExceptionalResponse.success(ResolvedMark.preserved());
            }
            // Always derive the stored cursor from persisted metadata so a forged cursor
            // timestamp cannot wedge the monotonic cursor in the future.
            final var persisted = found.response();
            return ExceptionalResponse.success(ResolvedMark.of(
                    MessageCursor.of(persisted.metadata().createdAt(), persisted.metadata().id())));
        }
        return ExceptionalResponse.failure();
    }

    private ExceptionalResponse<MarkedCursor> upsertCursor(final String agentId, final String channelId,
            final String slug, final MessageCursor target) {
        final var lock = writeLocks.computeIfAbsent(agentId + ":" + channelId, key -> new Object());
        synchronized (lock) {
            for (int attempt = 0; attempt < WRITE_RETRY_LIMIT; attempt++) {
                final var existingMap = loadAgentCursorRecords(agentId);
                if (existingMap.wasError()) {
                    return ExceptionalResponse.failure();
                }
                final var existing = existingMap.response().get(channelId);
                final var result = upsertWithExisting(agentId, channelId, slug, target, existing);
                if (result.wasNoError()) {
                    return result;
                }
            }
            return ExceptionalResponse.failure();
        }
    }

    private ExceptionalResponse<MarkedCursor> upsertWithExisting(final String agentId, final String channelId,
            final String slug, final MessageCursor target, final AetherPersisted<ReadCursorDto> existing) {
        if (Objects.nonNull(existing)) {
            final var currentDecoded = ExceptionalSupplier.of(
                    () -> MessageCursor.decode(existing.resource().lastReadCursor())).execute();
            if (currentDecoded.wasNoError() && !target.isNewerThan(currentDecoded.response())) {
                return ExceptionalResponse.success(new MarkedCursor(
                        channelId, slug, existing.resource().lastReadMessageId(), existing.resource().lastReadCursor()));
            }
            final var encoded = target.encode();
            final var dto = new ReadCursorDto(agentId, channelId, target.id(), encoded);
            final var updated = cursors.update(e -> { }, AetherPrincipal.system(), existing.metadata().id(),
                    dto, existing.metadata().version(), UpdateOptions.defaults());
            if (updated.wasError()) {
                return ExceptionalResponse.failure();
            }
            return ExceptionalResponse.success(new MarkedCursor(channelId, slug, target.id(), encoded));
        }

        final var encoded = target.encode();
        final var dto = new ReadCursorDto(agentId, channelId, target.id(), encoded);
        final var created = cursors.create(e -> { }, AetherPrincipal.system(), dto);
        if (created.wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(new MarkedCursor(channelId, slug, target.id(), encoded));
    }

    private ExceptionalResponse<Map<String, MessageCursor>> loadAgentCursors(final String agentId) {
        final var records = loadAgentCursorRecords(agentId);
        if (records.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var map = new HashMap<String, MessageCursor>();
        for (final var entry : records.response().entrySet()) {
            final var decoded = ExceptionalSupplier.of(
                    () -> MessageCursor.decode(entry.getValue().resource().lastReadCursor())).execute();
            if (decoded.wasNoError()) {
                map.put(entry.getKey(), decoded.response());
            }
        }
        return ExceptionalResponse.success(map);
    }

    private ExceptionalResponse<Map<String, AetherPersisted<ReadCursorDto>>> loadAgentCursorRecords(
            final String agentId) {
        final var listed = cursors.list(e -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var byChannel = new HashMap<String, AetherPersisted<ReadCursorDto>>();
        for (final var item : listed.response()) {
            if (agentId.equals(item.resource().agentId())) {
                byChannel.merge(item.resource().channelId(), item, ReadCursorService::newerCursorRecord);
            }
        }
        return ExceptionalResponse.success(byChannel);
    }

    private static AetherPersisted<ReadCursorDto> newerCursorRecord(
            final AetherPersisted<ReadCursorDto> left,
            final AetherPersisted<ReadCursorDto> right) {
        final var leftDecoded = ExceptionalSupplier.of(
                () -> MessageCursor.decode(left.resource().lastReadCursor())).execute();
        final var rightDecoded = ExceptionalSupplier.of(
                () -> MessageCursor.decode(right.resource().lastReadCursor())).execute();
        if (leftDecoded.wasError()) {
            return right;
        }
        if (rightDecoded.wasError()) {
            return left;
        }
        return rightDecoded.response().isNewerThan(leftDecoded.response()) ? right : left;
    }

    private ExceptionalResponse<MarkedCursor> storedCursor(final String agentId, final String channelId,
            final String slug) {
        final var records = loadAgentCursorRecords(agentId);
        if (records.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var existing = records.response().get(channelId);
        if (Objects.isNull(existing)) {
            return ExceptionalResponse.success(new MarkedCursor(channelId, slug, null, null));
        }
        return ExceptionalResponse.success(new MarkedCursor(channelId, slug, existing.resource().lastReadMessageId(),
                existing.resource().lastReadCursor()));
    }

    private static boolean hiddenFromUnread(final MessageDto message, final boolean includeArchived) {
        if (message.isSummary()) {
            return true;
        }
        if (message.isArchived()) {
            return !includeArchived;
        }
        return message.suppressesUnread();
    }

    private static boolean isCursorNoOp(final MessageDto message) {
        return message.isArchived() || message.isSummary();
    }

    private static void filterUnread(final List<AetherPersisted<MessageDto>> list,
            final AfterBound explicitAfter, final MessageCursor storedCursor) {
        if (Objects.nonNull(explicitAfter)) {
            list.removeIf(m -> !explicitAfter.matches(m.metadata().createdAt(), m.metadata().id()));
        } else if (Objects.nonNull(storedCursor)) {
            list.removeIf(m -> !MessageCursor.of(m.metadata().createdAt(), m.metadata().id()).isNewerThan(storedCursor));
        }
    }

    /**
     * A mark-read target. {@code unchanged} means the stored cursor must be left as it is.
     *
     * @param cursor cursor to store, or null when there is nothing to mark
     * @param unchanged true when the call is a no-op success
     */
    private record ResolvedMark(MessageCursor cursor, boolean preserve) {
        private static ResolvedMark none() {
            return new ResolvedMark(null, false);
        }

        private static ResolvedMark preserved() {
            return new ResolvedMark(null, true);
        }

        private static ResolvedMark of(final MessageCursor cursor) {
            return new ResolvedMark(cursor, false);
        }
    }

    private enum BatchOutcome {
        ACKNOWLEDGED,
        STILL_UNREAD,
        UNKNOWN,
        INACCESSIBLE
    }

    private record NormalizedBatchIds(List<String> ordered, Set<String> validUuids) {
    }
}
