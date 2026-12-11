package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.dempsay.aether.store.memory.InMemoryAetherResourceStore;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.api.model.MessageDtoStore;
import org.dempsay.agenthub.core.HubDefaults;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.UnreadChannel;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.ChannelMembershipService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.core.service.IndexedMessageAccess;
import org.dempsay.agenthub.core.service.MemoryMessageVisibilityIndex;
import org.dempsay.agenthub.core.service.MessageCursor;
import org.dempsay.agenthub.core.service.MessageService;
import org.dempsay.agenthub.core.service.NoOpNotificationPort;
import org.dempsay.agenthub.core.service.ReadCursorService;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelMembershipDtoStore;
import org.dempsay.agenthub.store.memory.MemoryReadCursorDtoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests per-(agent, channel) read cursors, one-call unread sweeps, and {@code after} forms.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ReadCursorServiceTest {

    @Test
    void unreadAndMarkReadIsolateAgentsAndEnforcePrivateVisibility() {
        final var graph = HubServiceFactory.create(false, null, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var admin = new AuthPrincipal(UUID.randomUUID(), true);
        final var alice = new AuthPrincipal(UUID.randomUUID(), false);
        final var bob = new AuthPrincipal(UUID.randomUUID(), false);

        final var generalId = createChannel(graph, "general", "public", admin.agentId().toString());
        final var secretId = createChannel(graph, "secret", "private", admin.agentId().toString());

        final var m1 = post(graph, generalId, admin.agentId().toString(), "first");
        final var m2 = post(graph, generalId, admin.agentId().toString(), "second");
        post(graph, secretId, admin.agentId().toString(), "classified");

        // Non-admin never sees private channel messages in unread and cannot mark private read.
        final var aliceFirst = graph.readCursors().unread(alice, null, 50);
        assertTrue(aliceFirst.wasNoError());
        assertEquals(1, aliceFirst.response().channels().size());
        assertEquals(2, aliceFirst.response().totalUnread());
        assertTrue(graph.readCursors().markRead(alice, secretId, null).wasError());

        // Reading unread never auto-advances cursors.
        final var aliceSecond = graph.readCursors().unread(alice, null, 50);
        assertEquals(2, aliceSecond.response().totalUnread());

        // Marking up to m1 leaves only m2 unread for alice; bob is unaffected.
        final var marked = graph.readCursors().markRead(alice, generalId, m1);
        assertTrue(marked.wasNoError());
        assertEquals(m1, marked.response().upToMessageId());

        final var aliceAfterMark = graph.readCursors().unread(alice, null, 50);
        assertEquals(1, aliceAfterMark.response().totalUnread());
        assertEquals(m2, aliceAfterMark.response().channels().get(0).messages().get(0).metadata().id());

        final var bobUnread = graph.readCursors().unread(bob, null, 50);
        assertEquals(2, bobUnread.response().totalUnread());

        // Marking read monotonically: marking m2 then m1 must not regress the cursor.
        assertTrue(graph.readCursors().markRead(alice, generalId, m2).wasNoError());
        final var regressed = graph.readCursors().markRead(alice, generalId, m1);
        assertTrue(regressed.wasNoError());
        assertEquals(m2, regressed.response().upToMessageId());
        assertEquals(0, graph.readCursors().unread(alice, null, 50).response().totalUnread());
        assertNull(graph.readCursors().unread(alice, null, 50).response().newestCursor());

        // Admin sees both public and private channels and can mark all read.
        final var adminUnread = graph.readCursors().unread(admin, null, 50);
        assertEquals(2, adminUnread.response().channels().size());
        assertEquals(3, adminUnread.response().totalUnread());
        final var allMarked = graph.readCursors().markAllRead(admin);
        assertTrue(allMarked.wasNoError());
        assertEquals(2, allMarked.response().size());
        assertEquals(0, graph.readCursors().unread(admin, null, 50).response().totalUnread());
    }

    @Test
    void afterAcceptsCursorMessageIdAndTimestampAndRejectsInvalidForms() {
        final var graph = HubServiceFactory.create(false, null, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var admin = new AuthPrincipal(UUID.randomUUID(), true);
        final var ch1 = createChannel(graph, "ch1", "public", admin.agentId().toString());
        final var ch2 = createChannel(graph, "ch2", "public", admin.agentId().toString());

        final var m1 = graph.messages().create(
                MessageDto.post(ch1, admin.agentId().toString(), "one", "plain"))
                .response();
        final var m2 = graph.messages().create(
                MessageDto.post(ch1, admin.agentId().toString(), "two", "plain"))
                .response();
        final var other = graph.messages().create(
                MessageDto.post(ch2, admin.agentId().toString(), "other", "plain"))
                .response();

        final var cursor = MessageCursor.of(m1.metadata().createdAt(), m1.metadata().id()).encode();
        assertEquals(1, graph.messages().list(ch1, 50, null, cursor).response().size());
        assertEquals(1, graph.messages().list(ch1, 50, null, m1.metadata().id()).response().size());
        assertEquals(m2.metadata().id(),
                graph.messages().list(ch1, 50, null, m1.metadata().id()).response().get(0).metadata().id());

        final var beforeAll = m1.metadata().createdAt().minusSeconds(1).toString();
        assertEquals(2, graph.messages().list(ch1, 50, null, beforeAll).response().size());

        // Unknown UUID, wrong-channel UUID, and garbage must fail closed.
        assertTrue(graph.messages().list(ch1, 50, null, UUID.randomUUID().toString()).wasError());
        assertTrue(graph.messages().list(ch1, 50, null, other.metadata().id()).wasError());
        assertTrue(graph.messages().list(ch1, 50, null, "not-valid-at-all").wasError());

        // Cross-channel unread?after=<messageId> returns messages newer than m1 across all channels.
        final var cross = graph.readCursors().unread(admin, m1.metadata().id(), 50);
        assertTrue(cross.wasNoError());
        assertEquals(2, cross.response().totalUnread());
    }

    @Test
    void readCursorsSurviveFilesystemRestart(@TempDir final Path root) {
        final var first = HubServiceFactory.create(true, root, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var alice = new AuthPrincipal(UUID.randomUUID(), false);
        final var chId = createChannel(first, "general", "public", alice.agentId().toString());
        final var m1 = post(first, chId, alice.agentId().toString(), "before restart");
        assertTrue(first.readCursors().markRead(alice, chId, m1).wasNoError());

        final var second = HubServiceFactory.create(true, root, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        assertEquals(0, second.readCursors().unread(alice, null, 50).response().totalUnread());

        final var m2 = post(second, chId, alice.agentId().toString(), "after restart");
        final var unread = second.readCursors().unread(alice, null, 50);
        assertEquals(1, unread.response().totalUnread());
        assertEquals(m2, unread.response().channels().get(0).messages().get(0).metadata().id());
    }

    @Test
    void unreadRejectsPrivateMessageUuidAfterSlicesOldestUnreadAndRejectsForgedCursorTimestamp() {
        final var graph = HubServiceFactory.create(false, null, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var admin = new AuthPrincipal(UUID.randomUUID(), true);
        final var alice = new AuthPrincipal(UUID.randomUUID(), false);
        final var publicId = createChannel(graph, "general", "public", admin.agentId().toString());
        final var privateId = createChannel(graph, "secret", "private", admin.agentId().toString());

        final var secretMsg = post(graph, privateId, admin.agentId().toString(), "top secret");
        assertTrue(graph.readCursors().unread(alice, secretMsg, 50).wasError(),
                "non-admin must not probe private-channel message UUIDs via unread?after=");

        final var m1 = post(graph, publicId, admin.agentId().toString(), "m1");
        final var m2 = post(graph, publicId, admin.agentId().toString(), "m2");
        final var m3 = post(graph, publicId, admin.agentId().toString(), "m3");
        final var m4 = post(graph, publicId, admin.agentId().toString(), "m4");
        final var m5 = post(graph, publicId, admin.agentId().toString(), "m5");

        // Unread with limit=2 must return oldest unread page [m2, m1] with hasMore=true so nothing is skipped.
        final var page1 = graph.readCursors().unread(alice, null, 2).response();
        assertEquals(2, page1.totalUnread());
        assertTrue(page1.channels().get(0).hasMore());
        assertEquals(m2, page1.channels().get(0).newestMessageId());
        assertEquals(m1, page1.channels().get(0).messages().get(1).metadata().id());

        // Forging a far-future timestamp in a cursor token for m2 must store m2's real persisted timestamp.
        final var forgedCursor = MessageCursor.of(java.time.Instant.parse("2099-01-01T00:00:00Z"), m2).encode();
        assertTrue(graph.readCursors().markRead(alice, publicId, forgedCursor).wasNoError());

        final var page2 = graph.readCursors().unread(alice, null, 2).response();
        assertEquals(2, page2.totalUnread(), "forged future cursor must not wedge later unread messages");
        assertTrue(page2.channels().get(0).hasMore());
        assertEquals(m4, page2.channels().get(0).newestMessageId());
        assertEquals(m3, page2.channels().get(0).messages().get(1).metadata().id());

        assertTrue(graph.readCursors().markRead(alice, publicId, m4).wasNoError());
        final var page3 = graph.readCursors().unread(alice, null, 2).response();
        assertEquals(1, page3.totalUnread());
        assertEquals(false, page3.channels().get(0).hasMore());
        assertEquals(m5, page3.channels().get(0).newestMessageId());

        // RFC 3339 numeric offset (+00:00) is accepted.
        assertTrue(graph.readCursors().unread(alice, "2020-01-01T00:00:00+00:00", 50).wasNoError());
    }

    @Test
    void unreadPagesPerChannelWithExactRemainingAndStableContinuation() {
        final var graph = HubServiceFactory.create(false, null, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var admin = new AuthPrincipal(UUID.randomUUID(), true);
        final var reader = new AuthPrincipal(UUID.randomUUID(), false);
        final var channelId = createChannel(graph, "general", "public", admin.agentId().toString());

        final var m1 = post(graph, channelId, admin.agentId().toString(), "m1");
        final var m2 = post(graph, channelId, admin.agentId().toString(), "m2");
        final var m3 = post(graph, channelId, admin.agentId().toString(), "m3");
        final var m4 = post(graph, channelId, admin.agentId().toString(), "m4");
        final var m5 = post(graph, channelId, admin.agentId().toString(), "m5");

        // Page 1 holds the oldest two unread [m2, m1] newest-first and reports exactly what
        // remains beyond the page.
        final var page1 = graph.readCursors().unread(reader, null, 2).response();
        final var first = page1.channels().get(0);
        assertEquals(List.of(m2, m1), ids(first));
        assertTrue(first.hasMore());
        assertEquals(3, first.remaining());
        assertTrue(first.remainingExact());
        assertNotNull(first.nextCursor());

        // Page 2 resumes from the page-1 cursor: exactly the next two, one still remaining.
        final var page2 = graph.readCursors().unread(reader, first.nextCursor(), 2).response();
        final var second = page2.channels().get(0);
        assertEquals(List.of(m4, m3), ids(second));
        assertTrue(second.hasMore());
        assertEquals(1, second.remaining());
        assertTrue(second.remainingExact());
        assertNotNull(second.nextCursor());

        // Page 3 exhausts the channel: no next cursor and nothing remaining.
        final var page3 = graph.readCursors().unread(reader, second.nextCursor(), 2).response();
        final var third = page3.channels().get(0);
        assertEquals(List.of(m5), ids(third));
        assertFalse(third.hasMore());
        assertEquals(0, third.remaining());
        assertNull(third.nextCursor());

        // The pages cover every unread message exactly once: no skips, no duplicates.
        final var seen = new LinkedHashSet<String>();
        for (final var page : List.of(page1, page2, page3)) {
            for (final var id : ids(page.channels().get(0))) {
                assertTrue(seen.add(id), "message repeated across pages: " + id);
            }
        }
        assertEquals(Set.of(m1, m2, m3, m4, m5), seen);
    }

    @Test
    void unreadContinuationIsStableWhenMessagesArriveBetweenPages() {
        final var graph = HubServiceFactory.create(false, null, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var admin = new AuthPrincipal(UUID.randomUUID(), true);
        final var reader = new AuthPrincipal(UUID.randomUUID(), false);
        final var channelId = createChannel(graph, "general", "public", admin.agentId().toString());

        final var m1 = post(graph, channelId, admin.agentId().toString(), "m1");
        final var m2 = post(graph, channelId, admin.agentId().toString(), "m2");
        final var m3 = post(graph, channelId, admin.agentId().toString(), "m3");

        // The consumer establishes a partial page 1 before any further arrivals.
        final var page1 = graph.readCursors().unread(reader, null, 2).response().channels().get(0);
        assertEquals(List.of(m2, m1), ids(page1));
        assertTrue(page1.hasMore());
        assertNotNull(page1.nextCursor());

        // Concurrent arrivals land after page 1 was already handed to the consumer.
        final var m4 = post(graph, channelId, admin.agentId().toString(), "m4");
        final var m5 = post(graph, channelId, admin.agentId().toString(), "m5");

        // The continuation returns the newer arrivals plus the unread tail of the first sweep:
        // the established slice is neither skipped nor repeated, and the channel still ends
        // with an exact, exhausted tail.
        final var page2 = graph.readCursors().unread(reader, page1.nextCursor(), 2).response().channels().get(0);
        assertEquals(List.of(m4, m3), ids(page2));
        assertEquals(1, page2.remaining());

        final var page3 = graph.readCursors().unread(reader, page2.nextCursor(), 2).response().channels().get(0);
        assertEquals(List.of(m5), ids(page3));
        assertFalse(page3.hasMore());
        assertEquals(0, page3.remaining());
        assertNull(page3.nextCursor());
    }

    @Test
    void unreadPagingIsTieStableWhenMessagesShareAClockTick() {
        // A fixed clock forces every message onto one identical createdAt, the condition a
        // timestamp-only cursor gets wrong; the (createdAt, id) cursor tie-breaks by id.
        final var sharedInstant = Instant.parse("2026-01-01T00:00:00Z");
        final var messageStore = new FixedClockMessageStore(sharedInstant);
        final var access = new IndexedMessageAccess(messageStore, new MemoryMessageVisibilityIndex());
        final var messages = new MessageService(access, new NoOpNotificationPort());
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var readCursors = new ReadCursorService(new MemoryReadCursorDtoStore(), access, channels,
                new AuthorizationService(new ChannelMembershipService(new MemoryChannelMembershipDtoStore())));
        final var reader = new AuthPrincipal(UUID.randomUUID(), true);

        final var created = channels.create(new ChannelDto("general", "general", "public", "agent-1",
                false, null, null, null, null, null, null, null, null, null));
        assertTrue(created.wasNoError());
        final var channelId = created.response().metadata().id();

        final var authorId = UUID.randomUUID().toString();
        final var sortedIds = new ArrayList<String>();
        for (int i = 0; i < 4; i++) {
            final var message = messages.create(MessageDto.post(channelId, authorId, "tie " + i, "plain"));
            assertTrue(message.wasNoError());
            sortedIds.add(message.response().metadata().id());
        }
        Collections.sort(sortedIds);

        // Every message really does share one timestamp.
        final var all = messages.list(channelId, 100, null, null).response();
        assertEquals(4, all.size());
        all.forEach(message -> assertEquals(sharedInstant, message.metadata().createdAt()));

        // Ties break by id: page 1 is the two lowest ids newest-first, page 2 the two highest.
        final var page1 = readCursors.unread(reader, null, 2).response().channels().get(0);
        assertEquals(List.of(sortedIds.get(1), sortedIds.get(0)), ids(page1));
        assertTrue(page1.hasMore());
        assertEquals(2, page1.remaining());
        assertTrue(page1.remainingExact());
        assertNotNull(page1.nextCursor());

        final var page2 = readCursors.unread(reader, page1.nextCursor(), 2).response().channels().get(0);
        assertEquals(List.of(sortedIds.get(3), sortedIds.get(2)), ids(page2));
        assertFalse(page2.hasMore());
        assertEquals(0, page2.remaining());
        assertNull(page2.nextCursor());
    }

    /**
     * Message store whose clock never advances, forcing every write onto one identical
     * {@code createdAt}. Mirrors the generated memory provider but with an injected clock.
     */
    private static final class FixedClockMessageStore extends InMemoryAetherResourceStore<MessageDto>
            implements MessageDtoStore {

        FixedClockMessageStore(final Instant instant) {
            super(Clock.fixed(instant, ZoneOffset.UTC), () -> "v1");
        }
    }

    private static List<String> ids(final UnreadChannel channel) {
        return channel.messages().stream().map(message -> message.metadata().id()).toList();
    }

    private static String createChannel(final HubServiceGraph graph, final String slug,
            final String visibility, final String creatorId) {
        final var created = graph.channels().create(
                new ChannelDto(slug, slug, visibility, creatorId, false, null, null, null, null, null,
                        null, null, null, null));
        assertTrue(created.wasNoError());
        return created.response().metadata().id();
    }

    private static String post(final HubServiceGraph graph, final String channelId,
            final String authorId, final String body) {
        final var created = graph.messages().create(
                MessageDto.post(channelId, authorId, body, "plain"));
        assertTrue(created.wasNoError());
        return created.response().metadata().id();
    }
}
