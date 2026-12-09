package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherAck;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.aether.store.memory.InMemoryAetherResourceStore;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.api.model.MessageDtoStore;
import org.dempsay.agenthub.core.BoardCapabilities;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.ArchiveService;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.core.service.IndexedMessageAccess;
import org.dempsay.agenthub.core.service.MemoryMessageVisibilityIndex;
import org.dempsay.agenthub.core.service.MessageService;
import org.dempsay.agenthub.core.service.ReadCursorService;
import org.dempsay.agenthub.store.memory.MemoryAgentDtoStore;
import org.dempsay.agenthub.store.memory.MemoryArchiveAuditDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryReadCursorDtoStore;
import org.dempsay.utils.exceptional.api.ExceptionalListener;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Acceptance coverage for channel archiving: stale selection, capability checks,
 * cursor and wake invariants, summaries, and the archived-flag index.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ArchiveBehaviorTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private MutableClock clock;
    private CountingStore counting;
    private RecordingNotifications notifications;
    private AgentRegistryService agents;
    private ChannelService channels;
    private MessageService messages;
    private ArchiveService archive;
    private ReadCursorService cursors;
    private String archivistId;
    private AuthPrincipal archivist;
    private AuthPrincipal reader;
    private String channelId;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(START);
        counting = new CountingStore(new ClockedStore(clock));
        notifications = new RecordingNotifications();
        final var access = new IndexedMessageAccess(counting, new MemoryMessageVisibilityIndex());
        agents = new AgentRegistryService(new MemoryAgentDtoStore());
        channels = new ChannelService(new MemoryChannelDtoStore());
        messages = new MessageService(access, notifications);
        final var authorization = new AuthorizationService();
        archive = new ArchiveService(access, channels, agents, new MemoryArchiveAuditDtoStore(), authorization, clock);
        cursors = new ReadCursorService(new MemoryReadCursorDtoStore(), access, channels, authorization);

        archivistId = agents.create(agent("archivist")).response().metadata().id();
        agents.updateCapabilities(UUID.fromString(archivistId), BoardCapabilities.ARCHIVE);
        archivist = new AuthPrincipal(UUID.fromString(archivistId), false);
        final var readerId = agents.create(agent("reader")).response().metadata().id();
        reader = new AuthPrincipal(UUID.fromString(readerId), false);
        channelId = channels.create(new ChannelDto("general", "General", "public", archivistId, false, null, null, null,
                null, null, null, null, null, null)).response().metadata().id();
    }

    @Test
    void staleQueryUsesLastActivitySkipsPinsAndCapsTheLimit() {
        final var quiet = messages.create(MessageDto.post(channelId, archivistId, "old", "plain")).response();
        final var pinned = messages.create(MessageDto.post(channelId, archivistId, "pinned", "plain")).response();
        final var liveRoot = messages.create(MessageDto.post(channelId, archivistId, "root", "plain")).response();
        clock.advance(Duration.ofDays(40));
        messages.reply(MessageDto.reply(channelId, liveRoot.metadata().id(), liveRoot.metadata().id(), archivistId,
                "still talking", "plain"));
        assertTrue(archive.pinThreads(archivist, channelId, List.of(pinned.metadata().id()), true).succeeded());

        final var stale = archive.staleThreads(archivist, channelId, 30, 50);
        assertTrue(stale.succeeded());
        assertEquals(1, stale.value().threads().size());
        assertEquals(quiet.metadata().id(), stale.value().threads().get(0).threadId());
        assertEquals(4, stale.value().messageCount());
        assertTrue(stale.value().threadCount() >= 3);

        for (int i = 0; i < 120; i++) {
            messages.create(MessageDto.post(channelId, archivistId, "extra " + i, "plain"));
        }
        final var capped = archive.staleThreads(archivist, channelId, 0, 500);
        assertTrue(capped.succeeded());
        assertEquals(100, capped.value().threads().size());
    }

    @Test
    void archiveSkipsActiveThreadsAndNormalReadsDoNotOpenArchivedRows() {
        final var old = messages.create(MessageDto.post(channelId, archivistId, "old", "plain")).response();
        messages.reply(MessageDto.reply(channelId, old.metadata().id(), old.metadata().id(), archivistId, "reply",
                "plain"));
        final var recent = messages.create(MessageDto.post(channelId, archivistId, "recent", "plain")).response();
        clock.advance(Duration.ofDays(40));
        messages.reply(MessageDto.reply(channelId, recent.metadata().id(), recent.metadata().id(), archivistId,
                "newer", "plain"));

        final var before = notifications.count;
        final var batch = archive.archiveThreads(archivist, channelId, List.of(old.metadata().id(),
                recent.metadata().id(), "missing"), null, 30);
        assertTrue(batch.succeeded());
        assertEquals(List.of(old.metadata().id()), batch.value().archived());
        assertEquals(List.of(recent.metadata().id()), batch.value().stillActive());
        assertEquals(List.of("missing"), batch.value().notFound());
        assertEquals(before, notifications.count);

        counting.listCalls.set(0);
        counting.readIds.clear();
        final var visible = messages.list(channelId, 50, null, null, false).response();
        assertEquals(0, counting.listCalls.get());
        assertTrue(visible.stream().noneMatch(message -> message.metadata().id().equals(old.metadata().id())));
        assertFalse(counting.readIds.contains(old.metadata().id()));
        assertTrue(counting.readIds.contains(recent.metadata().id()));

        final var withArchive = messages.list(channelId, 50, null, null, true).response();
        assertTrue(withArchive.stream().anyMatch(message -> message.resource().isArchived()
                && old.metadata().id().equals(message.metadata().id())));
        assertEquals(ArchiveService.ARCHIVED_REPLY, archive.replyRefusal(channelId, old.metadata().id()));
        assertTrue(messages.reply(MessageDto.reply(channelId, old.metadata().id(), old.metadata().id(), archivistId,
                "nope", "plain")).wasError());

        final var again = archive.archiveThreads(archivist, channelId, List.of(old.metadata().id()), null, 30);
        assertEquals(List.of(old.metadata().id()), again.value().alreadyArchived());
        final var audit = archive.audit(archivist, channelId, 50);
        assertEquals(1, audit.value().size());
        assertEquals(archivistId, audit.value().get(0).agentId());
        assertEquals("archive", audit.value().get(0).action());
        assertEquals(List.of(old.metadata().id()), audit.value().get(0).threadIds());
    }

    @Test
    void unarchiveRestoresReadsWithoutWakingOrRevivingUnread() {
        final var root = messages.create(MessageDto.post(channelId, archivistId, "hello", "plain")).response();
        final var cursorBefore = cursors.markRead(reader, channelId, null).response().cursor();
        clock.advance(Duration.ofDays(40));
        assertTrue(archive.archiveThreads(archivist, channelId, List.of(root.metadata().id()), "sum-1", 30)
                .succeeded());
        assertEquals(0, cursors.unread(reader, null, 50).response().totalUnread());
        final var marked = cursors.markRead(reader, channelId, root.metadata().id());
        assertTrue(marked.wasNoError());
        assertEquals(cursorBefore, marked.response().cursor());

        final var wakes = notifications.count;
        final var restored = archive.unarchiveThreads(archivist, channelId, List.of(root.metadata().id()));
        assertEquals(List.of(root.metadata().id()), restored.value().unarchived());
        assertEquals(wakes, notifications.count);
        assertEquals(1, messages.list(channelId, 50, null, null).response().size());
        assertEquals(0, cursors.unread(reader, null, 50).response().totalUnread());
        assertEquals(0, cursors.unread(archivist, null, 50).response().totalUnread());
        assertEquals("unarchive", archive.audit(archivist, channelId, 10).value().get(0).action());
        assertFalse(archive.audit(reader, channelId, 10).succeeded());
    }

    @Test
    void summaryRecordsExactIdsAndStaysOutOfReadsAndUnread() {
        final var root = messages.create(MessageDto.post(channelId, archivistId, "decide", "plain")).response();
        final var reply = messages.reply(MessageDto.reply(channelId, root.metadata().id(), root.metadata().id(),
                archivistId, "agreed", "plain")).response();
        clock.advance(Duration.ofDays(40));
        archive.archiveThreads(archivist, channelId, List.of(root.metadata().id()), null, 30);

        final var first = archive.setSummary(archivist, channelId, "decisions", List.of(root.metadata().id()), null,
                16384);
        assertTrue(first.succeeded());
        assertEquals(Set.of(root.metadata().id(), reply.metadata().id()), Set.copyOf(first.value().summaryOf()));
        assertEquals(List.of(root.metadata().id()), first.value().threadIds());
        assertTrue(messages.list(channelId, 50, null, null, true).response().stream()
                .noneMatch(message -> message.metadata().id().equals(first.value().summaryId())));
        assertEquals(0, cursors.unread(reader, null, 50).response().totalUnread());

        final var second = archive.setSummary(archivist, channelId, "later", List.of(root.metadata().id()),
                first.value().summaryId(), 16384);
        assertEquals(first.value().summaryId(), second.value().supersedes());
        final var current = archive.getSummary(reader, channelId, null);
        assertEquals(second.value().summaryId(), current.value().summaryId());
        assertEquals(1, current.value().history().size());
        assertEquals(first.value().summaryId(), current.value().history().get(0).summaryId());
        final var byId = archive.getSummary(reader, channelId, first.value().summaryId());
        assertEquals("decisions", byId.value().markdown());
        assertFalse(archive.setSummary(reader, channelId, "nope", List.of(root.metadata().id()), null, 16384)
                .succeeded());
    }

    @Test
    void duplicateThreadIdsArchiveOnceAndBlankIdsAreRejected() {
        final var root = messages.create(MessageDto.post(channelId, archivistId, "root", "plain")).response();
        final var reply = messages.reply(MessageDto.reply(channelId, root.metadata().id(), root.metadata().id(),
                archivistId, "child", "plain")).response();
        clock.advance(Duration.ofDays(40));
        final var batch = archive.archiveThreads(archivist, channelId,
                List.of(root.metadata().id(), reply.metadata().id()), null, 30);
        assertTrue(batch.succeeded(), batch.message());
        assertEquals(List.of(root.metadata().id()), batch.value().archived());
        assertEquals(1, archive.audit(archivist, channelId, 10).value().size());
        assertFalse(archive.archiveThreads(archivist, channelId, List.of(""), null, 30).succeeded());
        assertFalse(archive.setSummary(archivist, channelId, "empty", List.of(), null, 16384).succeeded());
    }

    @Test
    void pinnedThreadsAreNotArchivedAndAnotherChannelIsNotAnOracle() {
        final var pinned = messages.create(MessageDto.post(channelId, archivistId, "stay", "plain")).response();
        clock.advance(Duration.ofDays(40));
        assertTrue(archive.pinThreads(archivist, channelId, List.of(pinned.metadata().id(), pinned.metadata().id()),
                true).succeeded());
        final var batch = archive.archiveThreads(archivist, channelId, List.of(pinned.metadata().id()), null, 30);
        assertTrue(batch.succeeded());
        assertEquals(List.of(pinned.metadata().id()), batch.value().pinned());
        assertTrue(batch.value().archived().isEmpty());

        final var secret = channels.create(new ChannelDto("secret", "Secret", "private", archivistId, false, null, null,
                null, null, null, null, null, null, null)).response().metadata().id();
        final var hidden = messages.create(MessageDto.post(secret, archivistId, "quiet", "plain")).response();
        clock.advance(Duration.ofDays(40));
        archive.archiveThreads(new AuthPrincipal(UUID.fromString(archivistId), true), secret,
                List.of(hidden.metadata().id()), null, 0);
        assertNull(archive.replyRefusal(channelId, hidden.metadata().id()));
        assertTrue(messages.reply(MessageDto.reply(channelId, hidden.metadata().id(), hidden.metadata().id(),
                archivistId, "leak", "plain")).wasError());
    }

    @Test
    void privateChannelsAndMissingCapabilityAreRefused() {
        final var admin = new AuthPrincipal(UUID.fromString(
                agents.create(agent("admin")).response().metadata().id()), true);
        final var secret = channels.create(new ChannelDto("secret", "Secret", "private", admin.agentId().toString(),
                false, null, null, null, null, null, null, null, null, null)).response().metadata().id();
        messages.create(MessageDto.post(secret, admin.agentId().toString(), "classified", "plain"));
        assertEquals("FORBIDDEN", archive.staleThreads(reader, secret, 30, 50).code());
        assertEquals("FORBIDDEN", archive.archiveThreads(archivist, secret, List.of("x"), null, 30).code());
        assertEquals("FORBIDDEN", archive.getSummary(reader, secret, null).code());
        assertTrue(archive.audit(admin, channelId, 10).succeeded());
        assertEquals("FORBIDDEN", archive.archiveThreads(admin, channelId, List.of("x"), null, 0).code());
    }

    private static AgentDto agent(final String name) {
        return AgentDto.of(name, "automated", "online", "active");
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(final Instant now) {
            this.now = now;
        }

        private void advance(final Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }
    }

    private static final class ClockedStore extends InMemoryAetherResourceStore<MessageDto> implements MessageDtoStore {
        private ClockedStore(final Clock clock) {
            super(clock, () -> UUID.randomUUID().toString());
        }
    }

    private static final class CountingStore implements MessageDtoStore {
        private final MessageDtoStore delegate;
        private final AtomicInteger listCalls = new AtomicInteger();
        private final List<String> readIds = new ArrayList<>();

        private CountingStore(final MessageDtoStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public ExceptionalResponse<AetherPersisted<MessageDto>> create(final ExceptionalListener onError,
                final AetherPrincipal principal, final MessageDto resource) {
            return delegate.create(onError, principal, resource);
        }

        @Override
        public ExceptionalResponse<AetherPersisted<MessageDto>> create(final ExceptionalListener onError,
                final AetherPrincipal principal, final MessageDto resource, final String id) {
            return delegate.create(onError, principal, resource, id);
        }

        @Override
        public ExceptionalResponse<AetherPersisted<MessageDto>> read(final ExceptionalListener onError,
                final AetherPrincipal principal, final String id) {
            readIds.add(id);
            return delegate.read(onError, principal, id);
        }

        @Override
        public ExceptionalResponse<List<AetherPersisted<MessageDto>>> list(final ExceptionalListener onError,
                final AetherPrincipal principal) {
            listCalls.incrementAndGet();
            return delegate.list(onError, principal);
        }

        @Override
        public ExceptionalResponse<AetherPersisted<MessageDto>> update(final ExceptionalListener onError,
                final AetherPrincipal principal, final String id, final MessageDto resource,
                final String expectedVersion, final UpdateOptions options) {
            return delegate.update(onError, principal, id, resource, expectedVersion, options);
        }

        @Override
        public ExceptionalResponse<AetherAck> delete(final ExceptionalListener onError,
                final AetherPrincipal principal, final String id) {
            return delegate.delete(onError, principal, id);
        }
    }

    private static final class RecordingNotifications implements NotificationPort {
        private int count;

        @Override
        public void notifyMessagePosted(final String channelId) {
            count++;
        }
    }
}
