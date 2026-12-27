package org.dempsay.agenthub.core.service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.api.model.ReadCursorDto;
import org.dempsay.agenthub.api.model.ReadCursorDtoStore;
import org.dempsay.agenthub.core.port.AgentRegistryPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.AuthorizationPort;
import org.dempsay.agenthub.core.port.ChannelPort;
import org.dempsay.agenthub.core.port.MessageSearchPage;
import org.dempsay.agenthub.core.port.MessageSearchPort;
import org.dempsay.agenthub.core.port.MessageSearchQuery;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Shared Aether-backed implementation of cross-channel message search.
 *
 * <p>Owns all search and unread query logic: accessible active-channel resolution, indexed message
 * loading, archived/summary/unread-suppression handling, every filter, newest-first
 * {@code (createdAt, id)} ordering, and bounded cursor pagination with exact {@code remaining}
 * counts. Both REST {@code GET /api/v1/search} and {@link ReadCursorService#unread} delegate here.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public final class MessageSearchService implements MessageSearchPort {
    private static final String PUBLIC_VISIBILITY = "public";
    private static final MessageSearchPage EMPTY_PAGE = new MessageSearchPage(List.of(), 0, null);
    private static final Comparator<AetherPersisted<MessageDto>> NEWEST_FIRST = Comparator
            .comparing((AetherPersisted<MessageDto> m) -> m.metadata().createdAt())
            .thenComparing((AetherPersisted<MessageDto> m) -> m.metadata().id())
            .reversed();

    private final ReadCursorDtoStore cursors;
    private final IndexedMessageAccess messages;
    private final ChannelPort channels;
    private final AgentRegistryPort agents;
    private final AuthorizationPort authorization;

    /**
     * Creates the message search service.
     *
     * @param cursors read cursor store (consulted when {@code unread} is true without {@code after})
     * @param messages indexed message access; archived rows are not opened unless requested
     * @param channels channel port
     * @param agents agent registry for resolving author names, or null when only UUID author filters apply
     * @param authorization authorization port
     */
    public MessageSearchService(
            final ReadCursorDtoStore cursors,
            final IndexedMessageAccess messages,
            final ChannelPort channels,
            final AgentRegistryPort agents,
            final AuthorizationPort authorization) {
        this.cursors = cursors;
        this.messages = messages;
        this.channels = channels;
        this.agents = agents;
        this.authorization = authorization;
    }

    @Override
    public Outcome<MessageSearchPage> search(final AuthPrincipal principal, final MessageSearchQuery rawQuery) {
        if (Objects.isNull(principal)) {
            return Outcome.fail(INTERNAL, "Authenticated principal is required");
        }
        final var query = Objects.isNull(rawQuery) ? MessageSearchQuery.empty() : rawQuery;

        final var parsed = parseQuery(query, principal);
        if (!parsed.succeeded()) {
            return Outcome.fail(parsed.code(), parsed.message());
        }
        final var resolved = parsed.value();
        if (Objects.isNull(resolved)) {
            return Outcome.ok(EMPTY_PAGE);
        }

        final Map<String, MessageCursor> storedCursors;
        if (query.unread() && Objects.isNull(resolved.explicitAfter())) {
            final var loaded = loadAgentCursors(principal.agentId().toString());
            if (loaded.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to load read cursors");
            }
            storedCursors = loaded.response();
        } else {
            storedCursors = Map.of();
        }

        final var matched = collectMatches(resolved, storedCursors);
        if (matched.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to load messages");
        }
        return Outcome.ok(slicePage(matched.response(), resolved.effectiveLimit()));
    }

    private Outcome<ResolvedQuery> parseQuery(final MessageSearchQuery query, final AuthPrincipal principal) {
        final int effectiveLimit;
        if (Objects.isNull(query.limit())) {
            effectiveLimit = DEFAULT_LIMIT;
        } else {
            final int requested = query.limit().intValue();
            if (requested < 1 || requested > MAX_LIMIT) {
                return Outcome.fail(VALIDATION_LIMIT, "limit must be between 1 and " + MAX_LIMIT);
            }
            effectiveLimit = requested;
        }

        final Instant sinceInstant;
        if (hasText(query.since())) {
            final var parsed = parseInstant(query.since());
            if (parsed.wasError()) {
                return Outcome.fail(VALIDATION_SINCE, "since must be a valid ISO-8601 timestamp");
            }
            sinceInstant = parsed.response();
        } else {
            sinceInstant = null;
        }

        final Instant untilInstant;
        if (hasText(query.until())) {
            final var parsed = parseInstant(query.until());
            if (parsed.wasError()) {
                return Outcome.fail(VALIDATION_UNTIL, "until must be a valid ISO-8601 timestamp");
            }
            untilInstant = parsed.response();
        } else {
            untilInstant = null;
        }

        final MessageCursor pageCursor;
        if (hasText(query.cursor())) {
            final var trimmed = query.cursor().trim();
            final var parsed = ExceptionalSupplier.of(() -> MessageCursor.decode(trimmed)).execute();
            if (parsed.wasError()) {
                return Outcome.fail(VALIDATION_CURSOR, "Malformed cursor: " + trimmed);
            }
            pageCursor = parsed.response();
        } else {
            pageCursor = null;
        }

        final String threadRootId;
        if (hasText(query.thread())) {
            final var trimmed = query.thread().trim();
            if (!isUuid(trimmed)) {
                return Outcome.fail(VALIDATION_THREAD, "thread must be a valid message UUID");
            }
            threadRootId = UUID.fromString(trimmed).toString();
        } else {
            threadRootId = null;
        }

        final var accessible = accessibleChannels(principal);
        if (accessible.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to load channels");
        }
        final var accessibleIds = new HashSet<String>();
        for (final var channel : accessible.response()) {
            accessibleIds.add(channel.metadata().id());
        }

        // Validate `after` against all accessible channels before any empty-result short-circuit,
        // so malformed tokens and private-channel message UUID probes fail consistently with 422.
        final AfterBound explicitAfter;
        if (hasText(query.after())) {
            final var parsed = AfterBound.parse(query.after(), id -> readAccessibleMessage(id, accessibleIds), null);
            if (parsed.wasError()) {
                return Outcome.fail(VALIDATION_AFTER,
                        "after must be a valid cursor, message id, or ISO-8601 timestamp");
            }
            explicitAfter = parsed.response();
        } else {
            explicitAfter = null;
        }

        final List<AetherPersisted<ChannelDto>> targetChannels;
        if (hasText(query.channel())) {
            final var matched = findAccessibleChannel(accessible.response(), query.channel().trim());
            if (Objects.isNull(matched)) {
                // Unknown and inaccessible private channels both return empty results without leaking existence.
                return Outcome.ok(null);
            }
            targetChannels = List.of(matched);
        } else {
            targetChannels = accessible.response();
        }

        final Set<String> authorIds;
        if (hasText(query.author())) {
            final var resolved = resolveAuthorIds(query.author().trim());
            if (resolved.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to load agents");
            }
            authorIds = resolved.response();
            if (authorIds.isEmpty()) {
                return Outcome.ok(null);
            }
        } else {
            authorIds = null;
        }

        final String[] terms = hasText(query.q())
                ? query.q().trim().toLowerCase(Locale.ROOT).split("\\s+")
                : null;
        return Outcome.ok(new ResolvedQuery(query, targetChannels, effectiveLimit, sinceInstant, untilInstant,
                explicitAfter, authorIds, threadRootId, terms, pageCursor));
    }

    private ExceptionalResponse<List<AetherPersisted<MessageDto>>> collectMatches(
            final ResolvedQuery resolved, final Map<String, MessageCursor> storedCursors) {
        final var matched = new ArrayList<AetherPersisted<MessageDto>>();
        for (final var channel : resolved.targetChannels()) {
            final var channelId = channel.metadata().id();
            final var loadedMessages = messages.load(channelId, resolved.query().includeArchived());
            if (loadedMessages.wasError()) {
                return ExceptionalResponse.failure();
            }
            final var storedCursor = storedCursors.get(channelId);
            for (final var persisted : loadedMessages.response()) {
                if (matches(persisted, resolved, storedCursor)) {
                    matched.add(persisted);
                }
            }
        }
        return ExceptionalResponse.success(matched);
    }

    private static MessageSearchPage slicePage(final List<AetherPersisted<MessageDto>> matched,
            final int effectiveLimit) {
        matched.sort(NEWEST_FIRST);
        final int total = matched.size();
        final int pageSize = Math.min(total, effectiveLimit);
        final var page = List.copyOf(matched.subList(0, pageSize));
        final int remaining = total - pageSize;
        final String nextCursor = remaining > 0
                ? MessageCursor.of(page.get(pageSize - 1).metadata().createdAt(),
                        page.get(pageSize - 1).metadata().id()).encode()
                : null;
        return new MessageSearchPage(page, remaining, nextCursor);
    }

    /**
     * Reports whether a message must be omitted from unread sweeps.
     *
     * <p>Summaries are always omitted. Archived messages are omitted unless {@code includeArchived}
     * is true; when {@code includeArchived} is true, archived rows are included even though archiving
     * also sets {@code suppressUnread}. Live rows with {@code suppressUnread} set (e.g. unarchived
     * history) stay omitted from unread.
     *
     * @param message message payload
     * @param includeArchived whether archived messages are requested
     * @return true when hidden from unread
     */
    static boolean hiddenFromUnread(final MessageDto message, final boolean includeArchived) {
        if (message.isSummary()) {
            return true;
        }
        if (message.isArchived()) {
            return !includeArchived;
        }
        return message.suppressesUnread();
    }

    private static boolean matches(final AetherPersisted<MessageDto> persisted,
            final ResolvedQuery resolved, final MessageCursor storedCursor) {
        final var query = resolved.query();
        final var message = persisted.resource();
        if (message.isSummary()) {
            return false;
        }
        if (message.isArchived() && !query.includeArchived()) {
            return false;
        }
        final var createdAt = persisted.metadata().createdAt();
        final var id = persisted.metadata().id();

        if (query.unread()) {
            if (hiddenFromUnread(message, query.includeArchived())) {
                return false;
            }
            if (Objects.nonNull(resolved.explicitAfter())) {
                if (!resolved.explicitAfter().matches(createdAt, id)) {
                    return false;
                }
            } else if (Objects.nonNull(storedCursor)
                    && !MessageCursor.of(createdAt, id).isNewerThan(storedCursor)) {
                return false;
            }
        } else if (Objects.nonNull(resolved.explicitAfter())
                && !resolved.explicitAfter().matches(createdAt, id)) {
            return false;
        }

        if (Objects.nonNull(resolved.sinceInstant()) && createdAt.isBefore(resolved.sinceInstant())) {
            return false;
        }
        if (Objects.nonNull(resolved.untilInstant()) && !createdAt.isBefore(resolved.untilInstant())) {
            return false;
        }
        if (Objects.nonNull(resolved.authorIds()) && !resolved.authorIds().contains(message.authorAgentId())) {
            return false;
        }
        if (Objects.nonNull(resolved.threadRootId())
                && !resolved.threadRootId().equalsIgnoreCase(message.threadRoot(id))) {
            return false;
        }
        if (Objects.nonNull(resolved.terms()) && !matchesKeywords(message, resolved.terms())) {
            return false;
        }
        if (Objects.nonNull(resolved.pageCursor())
                && !MessageCursor.of(createdAt, id).isOlderThan(resolved.pageCursor())) {
            return false;
        }
        return true;
    }

    private record ResolvedQuery(
            MessageSearchQuery query,
            List<AetherPersisted<ChannelDto>> targetChannels,
            int effectiveLimit,
            Instant sinceInstant,
            Instant untilInstant,
            AfterBound explicitAfter,
            Set<String> authorIds,
            String threadRootId,
            String[] terms,
            MessageCursor pageCursor) {
    }

    private static boolean matchesKeywords(final MessageDto message, final String[] terms) {
        // Deleted tombstones have suppressed content and must never match keyword queries.
        if (Boolean.TRUE.equals(message.deleted())) {
            return false;
        }
        final var body = Objects.isNull(message.body()) ? "" : message.body().toLowerCase(Locale.ROOT);
        final var headline = Objects.isNull(message.headline()) ? "" : message.headline().toLowerCase(Locale.ROOT);
        for (final var term : terms) {
            if (!body.contains(term) && !headline.contains(term)) {
                return false;
            }
        }
        return true;
    }

    private ExceptionalResponse<List<AetherPersisted<ChannelDto>>> accessibleChannels(final AuthPrincipal principal) {
        final var active = channels.listActive();
        if (active.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var allowed = new ArrayList<AetherPersisted<ChannelDto>>();
        for (final var channel : active.response()) {
            if (authorization.canAccessChannel(principal, channel.metadata().id(),
                    PUBLIC_VISIBILITY.equals(channel.resource().visibility()))) {
                allowed.add(channel);
            }
        }
        return ExceptionalResponse.success(allowed);
    }

    private static AetherPersisted<ChannelDto> findAccessibleChannel(
            final List<AetherPersisted<ChannelDto>> accessible, final String idOrSlug) {
        for (final var channel : accessible) {
            if (channel.metadata().id().equalsIgnoreCase(idOrSlug) || channel.resource().answersTo(idOrSlug)) {
                return channel;
            }
        }
        return null;
    }

    private ExceptionalResponse<Set<String>> resolveAuthorIds(final String author) {
        if (isUuid(author)) {
            return ExceptionalResponse.success(Set.of(UUID.fromString(author).toString()));
        }
        if (Objects.isNull(agents)) {
            return ExceptionalResponse.success(Set.of());
        }
        final var listed = agents.list();
        if (listed.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var ids = new HashSet<String>();
        for (final var agent : listed.response()) {
            if (author.equalsIgnoreCase(agent.resource().name())) {
                ids.add(agent.metadata().id());
            }
        }
        return ExceptionalResponse.success(ids);
    }

    private ExceptionalResponse<AetherPersisted<MessageDto>> readAccessibleMessage(
            final UUID messageId, final Set<String> accessibleChannelIds) {
        final var read = messages.read(messageId.toString());
        if (read.wasError() || !accessibleChannelIds.contains(read.response().resource().channelId())) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(read.response());
    }

    private ExceptionalResponse<Map<String, MessageCursor>> loadAgentCursors(final String agentId) {
        final var listed = cursors.list(e -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var byChannel = new HashMap<String, AetherPersisted<ReadCursorDto>>();
        for (final var item : listed.response()) {
            if (agentId.equals(item.resource().agentId())) {
                byChannel.merge(item.resource().channelId(), item, MessageSearchService::newerCursorRecord);
            }
        }
        final var map = new HashMap<String, MessageCursor>();
        for (final var entry : byChannel.entrySet()) {
            final var decoded = ExceptionalSupplier.of(
                    () -> MessageCursor.decode(entry.getValue().resource().lastReadCursor())).execute();
            if (decoded.wasNoError()) {
                map.put(entry.getKey(), decoded.response());
            }
        }
        return ExceptionalResponse.success(map);
    }

    static AetherPersisted<ReadCursorDto> newerCursorRecord(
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

    private static ExceptionalResponse<Instant> parseInstant(final String raw) {
        return ExceptionalSupplier.of(() -> OffsetDateTime.parse(raw.trim()).toInstant()).execute();
    }

    private static boolean hasText(final String value) {
        return Objects.nonNull(value) && !value.isBlank();
    }

    private static boolean isUuid(final String value) {
        if (value.length() != 36) {
            return false;
        }
        return ExceptionalSupplier.of(() -> UUID.fromString(value).toString().equalsIgnoreCase(value))
                .execute()
                .map(Boolean::booleanValue)
                .orElse(false);
    }
}
