package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.core.HubDefaults;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.ChannelMembershipPort;
import org.dempsay.agenthub.core.port.ReadCursorPort;
import org.dempsay.agenthub.core.service.MessageCursor;
import org.dempsay.agenthub.core.service.NoOpNotificationPort;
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
    void markReadBatchAdvancesContiguousPrefixAcrossChannelsStopsAtGapsAndIsIdempotent() {
        final var graph = HubServiceFactory.create(false, null, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var admin = new AuthPrincipal(UUID.randomUUID(), true);
        final var alice = new AuthPrincipal(UUID.randomUUID(), false);
        final var alphaId = createChannel(graph, "alpha", "public", admin.agentId().toString());
        final var betaId = createChannel(graph, "beta", "public", admin.agentId().toString());

        final var alpha = postOrdered(graph, alphaId, admin.agentId().toString(), "a1", "a2", "a3");
        final var beta = postOrdered(graph, betaId, admin.agentId().toString(), "b1", "b2");
        final var a1 = alpha.get(0);
        final var a2 = alpha.get(1);
        final var a3 = alpha.get(2);
        final var b1 = beta.get(0);
        final var b2 = beta.get(1);

        // Gap at head in alpha ([a2] only): nothing advances and marked is empty.
        final var headGap = graph.readCursors().markReadBatch(alice, List.of(a2));
        assertTrue(headGap.wasNoError());
        assertTrue(headGap.response().marked().isEmpty());
        assertTrue(headGap.response().acknowledged().isEmpty());
        assertEquals(List.of(a2), headGap.response().stillUnread());
        assertEquals(5, graph.readCursors().unread(alice, null, 50).response().totalUnread());

        // Batch across two channels: beta contiguous [b1, b2] advances to b2; alpha [a1, a3] stops at gap a2.
        final var batchIds = List.of(b2, a3, a1, b1);
        final var first = graph.readCursors().markReadBatch(alice, batchIds);
        assertTrue(first.wasNoError());
        final var result = first.response();
        assertEquals(List.of(b2, a1, b1), result.acknowledged());
        assertEquals(List.of(a3), result.stillUnread());
        assertTrue(result.unknown().isEmpty());
        assertTrue(result.inaccessible().isEmpty());
        assertEquals(2, result.marked().size());
        assertEquals("alpha", result.marked().get(0).channelSlug());
        assertEquals(a1, result.marked().get(0).upToMessageId());
        assertEquals("beta", result.marked().get(1).channelSlug());
        assertEquals(b2, result.marked().get(1).upToMessageId());

        // Unread still shows a2 and a3 in alpha, and nothing in beta.
        final var unreadAfter = graph.readCursors().unread(alice, null, 50).response();
        assertEquals(2, unreadAfter.totalUnread());
        assertEquals(1, unreadAfter.channels().size());
        assertEquals(List.of(a3, a2), unreadAfter.channels().get(0).messages().stream()
                .map(m -> m.metadata().id()).toList());

        // Idempotent: repeating the exact same batch returns an identical result and does not move cursors.
        final var repeat = graph.readCursors().markReadBatch(alice, batchIds);
        assertTrue(repeat.wasNoError());
        assertEquals(result, repeat.response());
        assertEquals(2, graph.readCursors().unread(alice, null, 50).response().totalUnread());

        // Already-read id acknowledged without regressing the cursor (beta cursor stays at b2 when passing b1).
        final var alreadyRead = graph.readCursors().markReadBatch(alice, List.of(b1));
        assertTrue(alreadyRead.wasNoError());
        assertEquals(List.of(b1), alreadyRead.response().acknowledged());
        assertEquals(1, alreadyRead.response().marked().size());
        assertEquals(b2, alreadyRead.response().marked().get(0).upToMessageId());
        assertEquals(2, graph.readCursors().unread(alice, null, 50).response().totalUnread());
    }

    @Test
    void markReadBatchPartitionsUnknownInaccessibleDuplicatesAndRejectsInvalidBatches() {
        final var graph = HubServiceFactory.create(false, null, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
        final var admin = new AuthPrincipal(UUID.randomUUID(), true);
        final var alice = new AuthPrincipal(UUID.randomUUID(), false);
        final var pubId = createChannel(graph, "general", "public", admin.agentId().toString());
        final var privId = createChannel(graph, "secret", "private", admin.agentId().toString());

        final var pub1 = post(graph, pubId, admin.agentId().toString(), "public one");
        final var priv1 = post(graph, privId, admin.agentId().toString(), "classified");
        final var missingId = UUID.randomUUID().toString();

        // Unknown UUID, malformed string, inaccessible private id, and duplicate mixed-case UUID.
        final var batch = graph.readCursors().markReadBatch(alice, List.of(
                "  not-a-uuid ",
                priv1,
                missingId.toUpperCase(Locale.ROOT),
                pub1.toUpperCase(Locale.ROOT),
                pub1,
                "not-a-uuid"));
        assertTrue(batch.wasNoError());
        final var result = batch.response();
        assertEquals(List.of(pub1), result.acknowledged());
        assertTrue(result.stillUnread().isEmpty());
        assertEquals(List.of("not-a-uuid", missingId), result.unknown());
        assertEquals(List.of(priv1), result.inaccessible());
        assertEquals(1, result.marked().size());
        assertEquals(pubId, result.marked().get(0).channelId());
        assertEquals(pub1, result.marked().get(0).upToMessageId());

        // Public channel advanced, while alice's unread is now 0 and private channel cursor never moved.
        assertEquals(0, graph.readCursors().unread(alice, null, 50).response().totalUnread());
        assertTrue(graph.memberships().setRole(
                privId, alice.agentId(), ChannelMembershipPort.MEMBER, admin.agentId().toString()).succeeded());
        final var afterGrant = graph.readCursors().unread(alice, null, 50).response();
        assertEquals(1, afterGrant.totalUnread());
        assertEquals(priv1, afterGrant.channels().get(0).messages().get(0).metadata().id());

        // Validation failures: null principal, null/empty/over-500 list, null or blank entry.
        assertTrue(graph.readCursors().markReadBatch(null, List.of(pub1)).wasError());
        assertTrue(graph.readCursors().markReadBatch(alice, null).wasError());
        assertTrue(graph.readCursors().markReadBatch(alice, List.of()).wasError());
        assertTrue(graph.readCursors().markReadBatch(alice, List.of("   ")).wasError());
        final var withNull = new ArrayList<String>();
        withNull.add(pub1);
        withNull.add(null);
        assertTrue(graph.readCursors().markReadBatch(alice, withNull).wasError());
        final var overLimit = new ArrayList<String>(ReadCursorPort.MAX_BATCH_MESSAGE_IDS + 1);
        for (int index = 0; index <= ReadCursorPort.MAX_BATCH_MESSAGE_IDS; index++) {
            overLimit.add(UUID.randomUUID().toString());
        }
        assertTrue(graph.readCursors().markReadBatch(alice, overLimit).wasError());
    }

    private static List<String> postOrdered(final HubServiceGraph graph, final String channelId,
            final String authorId, final String... bodies) {
        final var posted = new ArrayList<AetherPersisted<MessageDto>>(bodies.length);
        for (final var body : bodies) {
            final var created = graph.messages().create(MessageDto.post(channelId, authorId, body, "plain"));
            assertTrue(created.wasNoError());
            posted.add(created.response());
        }
        posted.sort(Comparator.comparing((AetherPersisted<MessageDto> m) -> m.metadata().createdAt())
                .thenComparing(m -> m.metadata().id()));
        return posted.stream().map(m -> m.metadata().id()).toList();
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
