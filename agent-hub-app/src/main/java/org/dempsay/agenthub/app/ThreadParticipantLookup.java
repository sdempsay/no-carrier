package org.dempsay.agenthub.app;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.core.port.MessagePort;
import org.dempsay.agenthub.core.service.MessageCursor;
import org.dempsay.agenthub.core.service.WakeRelevance;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Shared thread-participant lookup for {@link AgentWakeNotifier} and
 * {@link org.dempsay.agenthub.app.push.WebPushNotifier}.
 *
 * <p>Avoids repeating the channel-message scan when multiple listeners inspect the same posted
 * reply by caching the computed participant set per {@code messageId} in a small bounded LRU map,
 * and stops paging early once the scan has passed the thread root's timestamp.
 *
 * @since 1.1.0
 */
public final class ThreadParticipantLookup {
    private static final int PAGE = 100;
    private static final int MAX_PAGES = 50;
    private static final int MAX_CACHE_ENTRIES = 16;

    private final Map<String, Set<String>> cache = new LinkedHashMap<>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, Set<String>> eldest) {
            return size() > MAX_CACHE_ENTRIES;
        }
    };

    /**
     * Collects the author ids participating in {@code threadRootId} within {@code channelId}.
     *
     * <p>Results are cached by {@code messageId} so consecutive notification listeners handling
     * the same posted reply share a single scan.
     *
     * @param messages message store port
     * @param messageId posted reply id used as cache key, or null to bypass caching
     * @param channelId channel id
     * @param threadRootId thread root message id
     * @param parentMessageId direct parent message id (optional fallback if the thread root is
     *     beyond {@value #MAX_PAGES} pages)
     * @return immutable set of participating author agent ids
     */
    public Set<String> participants(
            final MessagePort messages,
            final String messageId,
            final String channelId,
            final String threadRootId,
            final String parentMessageId) {
        if (Objects.isNull(messages) || Objects.isNull(channelId) || channelId.isBlank()
                || Objects.isNull(threadRootId) || threadRootId.isBlank()) {
            return Set.of();
        }
        final var cacheable = Objects.nonNull(messageId) && !messageId.isBlank();
        if (cacheable) {
            synchronized (cache) {
                final var cached = cache.get(messageId);
                if (cached != null) {
                    return cached;
                }
            }
        }
        final var computed = scan(messages, channelId, threadRootId, parentMessageId);
        if (cacheable) {
            synchronized (cache) {
                cache.put(messageId, computed);
            }
        }
        return computed;
    }

    private static Set<String> scan(
            final MessagePort messages,
            final String channelId,
            final String threadRootId,
            final String parentMessageId) {
        final var ids = new ArrayList<String>();
        final var threadIds = new ArrayList<String>();
        final var authors = new ArrayList<String>();
        String before = null;
        Instant rootCreatedAt = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            final var listed = messages.list(channelId, PAGE, before, null);
            if (listed.wasError() || listed.response().isEmpty()) {
                break;
            }
            final List<AetherPersisted<MessageDto>> batch = listed.response();
            for (final var item : batch) {
                final var itemId = item.metadata().id();
                ids.add(itemId);
                threadIds.add(item.resource().threadId());
                authors.add(item.resource().authorAgentId());
                if (rootCreatedAt == null && threadRootId.equals(itemId)) {
                    rootCreatedAt = item.metadata().createdAt();
                }
            }
            if (batch.size() < PAGE) {
                break;
            }
            final var oldest = batch.get(batch.size() - 1);
            // Messages are ordered newest-first; once the oldest row on a page is strictly earlier
            // than the thread root, no further replies to that thread can appear on older pages.
            if (rootCreatedAt != null && oldest.metadata().createdAt().isBefore(rootCreatedAt)) {
                break;
            }
            final var next = MessageCursor.of(oldest.metadata().createdAt(), oldest.metadata().id()).encode();
            if (next.equals(before)) {
                break;
            }
            before = next;
        }
        final var found = new LinkedHashSet<>(WakeRelevance.participants(threadRootId, ids, threadIds, authors));
        if (rootCreatedAt == null) {
            addAuthorById(messages, threadRootId, found);
            addAuthorById(messages, parentMessageId, found);
        }
        return Set.copyOf(found);
    }

    private static void addAuthorById(final MessagePort messages, final String messageId, final Set<String> dest) {
        if (Objects.isNull(messageId) || messageId.isBlank()) {
            return;
        }
        final var parsed = ExceptionalSupplier.of(() -> UUID.fromString(messageId)).execute();
        if (parsed.wasNoError()) {
            final var fetched = messages.get(parsed.response());
            if (fetched.wasNoError() && Objects.nonNull(fetched.response().resource().authorAgentId())) {
                dest.add(fetched.response().resource().authorAgentId());
            }
        }
    }
}
