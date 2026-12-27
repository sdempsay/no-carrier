package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.core.BoardCapabilities;
import org.dempsay.agenthub.core.HubDefaults;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.MessageSearchPort;
import org.dempsay.agenthub.core.port.MessageSearchQuery;
import org.dempsay.agenthub.core.service.NoOpNotificationPort;
import org.junit.jupiter.api.Test;

/**
 * Core tests for {@link org.dempsay.agenthub.core.service.MessageSearchService} and
 * {@link org.dempsay.agenthub.core.service.ReadCursorService#unread} delegation.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class MessageSearchServiceTest {

    @Test
    void keywordsFilterMatchesBodyAndHeadlineCaseInsensitiveMultiTermAndSkipsTombstones() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var generalId = createChannel(graph, "general", "public", admin.agentId().toString());

        final var bodyMatch = post(graph, generalId, admin.agentId().toString(),
                "Deploy Alpha release to Staging now", null);
        final var headlineAndBody = post(graph, generalId, admin.agentId().toString(),
                "Everything passed staging checks", "Alpha Release Checklist");
        final var partialOnly = post(graph, generalId, admin.agentId().toString(),
                "Only alpha mentioned here", null);
        final var deletedTarget = post(graph, generalId, admin.agentId().toString(),
                "alpha staging secret", "Alpha Staging Headline");
        assertTrue(graph.messages().redact(UUID.fromString(deletedTarget.metadata().id()),
                admin.agentId().toString(), Instant.now().toString()).succeeded());

        final var result = graph.search().search(admin, new MessageSearchQuery(
                "  ALPHA   staging ", null, null, null, null, false, null, null, false, null, null));
        assertTrue(result.succeeded());
        final var ids = result.value().messages().stream().map(m -> m.metadata().id()).toList();
        assertEquals(2, ids.size());
        assertTrue(ids.contains(bodyMatch.metadata().id()));
        assertTrue(ids.contains(headlineAndBody.metadata().id()));
        assertFalse(ids.contains(partialOnly.metadata().id()));
        assertFalse(ids.contains(deletedTarget.metadata().id()),
                "deleted tombstone must not match keyword queries even on its headline");
        assertEquals(0, result.value().remaining());
        assertNull(result.value().nextCursor());
    }

    @Test
    void authorFilterMatchesByUuidAndCaseInsensitiveNameAndReturnsEmptyForUnknown() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var alice = createAgent(graph, "Alice", false);
        final var bob = createAgent(graph, "Bob", false);
        final var generalId = createChannel(graph, "general", "public", admin.agentId().toString());

        final var mAlice = post(graph, generalId, alice.agentId().toString(), "from alice", null);
        post(graph, generalId, bob.agentId().toString(), "from bob", null);

        final var byUuid = graph.search().search(bob, new MessageSearchQuery(
                null, alice.agentId().toString(), null, null, null, false, null, null, false, null, null));
        assertTrue(byUuid.succeeded());
        assertEquals(List.of(mAlice.metadata().id()),
                byUuid.value().messages().stream().map(m -> m.metadata().id()).toList());

        final var byName = graph.search().search(bob, new MessageSearchQuery(
                null, "aLiCe", null, null, null, false, null, null, false, null, null));
        assertTrue(byName.succeeded());
        assertEquals(List.of(mAlice.metadata().id()),
                byName.value().messages().stream().map(m -> m.metadata().id()).toList());

        final var unknownName = graph.search().search(bob, new MessageSearchQuery(
                null, "nobody", null, null, null, false, null, null, false, null, null));
        assertTrue(unknownName.succeeded());
        assertTrue(unknownName.value().messages().isEmpty());
        assertEquals(0, unknownName.value().remaining());
        assertNull(unknownName.value().nextCursor());

        final var unknownUuid = graph.search().search(bob, new MessageSearchQuery(
                null, UUID.randomUUID().toString(), null, null, null, false, null, null, false, null, null));
        assertTrue(unknownUuid.succeeded());
        assertTrue(unknownUuid.value().messages().isEmpty());
        assertEquals(0, unknownUuid.value().remaining());
    }

    @Test
    void channelFilterMatchesBySlugAliasAndUuidAndReturnsEmptyForUnknown() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var ch1 = createChannel(graph, "alpha", "public", admin.agentId().toString());
        final var ch2 = createChannel(graph, "beta", "public", admin.agentId().toString());

        final var m1 = post(graph, ch1, admin.agentId().toString(), "in alpha", null);
        post(graph, ch2, admin.agentId().toString(), "in beta", null);
        assertTrue(graph.channels().rename(UUID.fromString(ch1), "alpha-new", null).succeeded());

        for (final var filter : List.of("alpha-new", "alpha", ch1)) {
            final var res = graph.search().search(admin, new MessageSearchQuery(
                    null, null, filter, null, null, false, null, null, false, null, null));
            assertTrue(res.succeeded());
            assertEquals(List.of(m1.metadata().id()),
                    res.value().messages().stream().map(m -> m.metadata().id()).toList(),
                    "channel filter " + filter);
        }

        final var unknown = graph.search().search(admin, new MessageSearchQuery(
                null, null, "no-such-channel", null, null, false, null, null, false, null, null));
        assertTrue(unknown.succeeded());
        assertTrue(unknown.value().messages().isEmpty());
        assertEquals(0, unknown.value().remaining());
        assertNull(unknown.value().nextCursor());
    }

    @Test
    void sinceAndUntilBoundariesAreInclusiveAndExclusive() throws Exception {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var generalId = createChannel(graph, "general", "public", admin.agentId().toString());

        final var m1 = post(graph, generalId, admin.agentId().toString(), "first", null);
        Thread.sleep(15);
        final var m2 = post(graph, generalId, admin.agentId().toString(), "second", null);
        Thread.sleep(15);
        final var m3 = post(graph, generalId, admin.agentId().toString(), "third", null);

        // since=m2.createdAt is inclusive; until=m3.createdAt is exclusive -> only m2 matches.
        final var window = graph.search().search(admin, new MessageSearchQuery(
                null, null, null,
                m2.metadata().createdAt().toString(),
                m3.metadata().createdAt().toString(),
                false, null, null, false, null, null));
        assertTrue(window.succeeded());
        assertEquals(List.of(m2.metadata().id()),
                window.value().messages().stream().map(m -> m.metadata().id()).toList());

        // Exact until=m1.createdAt excludes m1.
        final var beforeFirst = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, null, m1.metadata().createdAt().toString(),
                false, null, null, false, null, null));
        assertTrue(beforeFirst.succeeded());
        assertTrue(beforeFirst.value().messages().isEmpty());

        final var badSince = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, "not-a-timestamp", null, false, null, null, false, null, null));
        assertFalse(badSince.succeeded());
        assertEquals(MessageSearchPort.VALIDATION_SINCE, badSince.code());

        final var badUntil = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, null, "not-a-timestamp", false, null, null, false, null, null));
        assertFalse(badUntil.succeeded());
        assertEquals(MessageSearchPort.VALIDATION_UNTIL, badUntil.code());
    }

    @Test
    void threadFilterMatchesRootAndAllRepliesAndRejectsInvalidUuid() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var generalId = createChannel(graph, "general", "public", admin.agentId().toString());

        final var root = post(graph, generalId, admin.agentId().toString(), "root post", "Topic");
        final var reply1 = graph.messages().reply(MessageDto.reply(
                generalId, root.metadata().id(), root.metadata().id(), admin.agentId().toString(), "reply 1", "plain"))
                .response();
        final var reply2 = graph.messages().reply(MessageDto.reply(
                generalId, root.metadata().id(), reply1.metadata().id(), admin.agentId().toString(), "reply 2", "plain"))
                .response();
        final var unrelated = post(graph, generalId, admin.agentId().toString(), "other thread", null);

        final var found = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, null, null, false, null, root.metadata().id(), false, null, null));
        assertTrue(found.succeeded());
        final var ids = found.value().messages().stream().map(m -> m.metadata().id()).toList();
        assertEquals(3, ids.size());
        assertTrue(ids.contains(root.metadata().id()));
        assertTrue(ids.contains(reply1.metadata().id()));
        assertTrue(ids.contains(reply2.metadata().id()));
        assertFalse(ids.contains(unrelated.metadata().id()));

        final var invalid = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, null, null, false, null, "not-a-uuid", false, null, null));
        assertFalse(invalid.succeeded());
        assertEquals(MessageSearchPort.VALIDATION_THREAD, invalid.code());
    }

    @Test
    void includeArchivedSuppressUnreadAndSummaryExclusionBehaveConsistently() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var archivist = createAgent(graph, "archivist", false);
        graph.agents().updateCapabilities(archivist.agentId(), BoardCapabilities.ARCHIVE);
        final var reader = createAgent(graph, "reader", false);
        final var generalId = createChannel(graph, "general", "public", admin.agentId().toString());

        final var archivedMsg = post(graph, generalId, admin.agentId().toString(), "needle archived", null);
        final var restoredMsg = post(graph, generalId, admin.agentId().toString(), "needle restored", null);
        final var liveMsg = post(graph, generalId, admin.agentId().toString(), "needle live", null);

        assertTrue(graph.archive().archiveThreads(archivist, generalId,
                List.of(archivedMsg.metadata().id(), restoredMsg.metadata().id()), null, 0).succeeded());
        assertTrue(graph.archive().unarchiveThreads(archivist, generalId,
                List.of(restoredMsg.metadata().id())).succeeded());
        assertTrue(graph.archive().setSummary(archivist, generalId,
                "needle summary markdown", List.of(archivedMsg.metadata().id()), null, 16384).succeeded());

        // Normal search (unread=false, includeArchived=false): live + restored appear; archived & summary excluded.
        final var normal = graph.search().search(reader, new MessageSearchQuery(
                "needle", null, null, null, null, false, null, null, false, null, null));
        assertTrue(normal.succeeded());
        final var normalIds = normal.value().messages().stream().map(m -> m.metadata().id()).toList();
        assertEquals(2, normalIds.size());
        assertTrue(normalIds.contains(liveMsg.metadata().id()));
        assertTrue(normalIds.contains(restoredMsg.metadata().id()));
        assertFalse(normalIds.contains(archivedMsg.metadata().id()));

        // includeArchived=true (unread=false): live + restored + archived appear; summary still excluded.
        final var withArchived = graph.search().search(reader, new MessageSearchQuery(
                "needle", null, null, null, null, false, null, null, true, null, null));
        assertTrue(withArchived.succeeded());
        assertEquals(3, withArchived.value().messages().size());
        assertTrue(withArchived.value().messages().stream().noneMatch(m -> m.resource().isSummary()));

        // unread=true, includeArchived=false: only liveMsg (restoredMsg has suppressUnread=true).
        final var unreadDefault = graph.search().search(reader, new MessageSearchQuery(
                "needle", null, null, null, null, true, null, null, false, null, null));
        assertTrue(unreadDefault.succeeded());
        assertEquals(List.of(liveMsg.metadata().id()),
                unreadDefault.value().messages().stream().map(m -> m.metadata().id()).toList());

        // unread=true, includeArchived=true: liveMsg + archivedMsg (restoredMsg still excluded; summary excluded).
        final var unreadArchived = graph.search().search(reader, new MessageSearchQuery(
                "needle", null, null, null, null, true, null, null, true, null, null));
        assertTrue(unreadArchived.succeeded());
        final var unreadArchivedIds = unreadArchived.value().messages().stream().map(m -> m.metadata().id()).toList();
        assertEquals(2, unreadArchivedIds.size());
        assertTrue(unreadArchivedIds.contains(liveMsg.metadata().id()));
        assertTrue(unreadArchivedIds.contains(archivedMsg.metadata().id()));
        assertFalse(unreadArchivedIds.contains(restoredMsg.metadata().id()));
    }

    @Test
    void paginationCursorWalkHasAccurateRemainingCountsAndNoGapsOrOverlaps() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var generalId = createChannel(graph, "general", "public", admin.agentId().toString());

        final var posted = new ArrayList<String>();
        for (int i = 1; i <= 7; i++) {
            posted.add(post(graph, generalId, admin.agentId().toString(), "msg-" + i, null).metadata().id());
        }

        final var walked = new ArrayList<String>();
        String cursor = null;
        final int[] expectedRemaining = {4, 1, 0};
        final int[] expectedSizes = {3, 3, 1};
        for (int pageIndex = 0; pageIndex < expectedSizes.length; pageIndex++) {
            final var outcome = graph.search().search(admin, new MessageSearchQuery(
                    null, null, null, null, null, false, null, null, false, cursor, Integer.valueOf(3)));
            assertTrue(outcome.succeeded());
            final var page = outcome.value();
            assertEquals(expectedSizes[pageIndex], page.messages().size());
            assertEquals(expectedRemaining[pageIndex], page.remaining());
            for (final var msg : page.messages()) {
                walked.add(msg.metadata().id());
            }
            if (page.remaining() > 0) {
                assertNotNull(page.nextCursor());
                cursor = page.nextCursor();
            } else {
                assertNull(page.nextCursor());
            }
        }
        assertEquals(7, walked.size());
        assertEquals(7, walked.stream().distinct().count(), "no duplicates across pages");

        // Invalid cursor fails validation.
        final var badCursor = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, null, null, false, null, null, false, "not-a-cursor", Integer.valueOf(10)));
        assertFalse(badCursor.succeeded());
        assertEquals(MessageSearchPort.VALIDATION_CURSOR, badCursor.code());
    }

    @Test
    void defaultAndMaxLimitAreEnforced() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var generalId = createChannel(graph, "general", "public", admin.agentId().toString());
        for (int i = 0; i < 105; i++) {
            post(graph, generalId, admin.agentId().toString(), "item-" + i, null);
        }

        final var defaultPage = graph.search().search(admin, MessageSearchQuery.empty());
        assertTrue(defaultPage.succeeded());
        assertEquals(50, defaultPage.value().messages().size());
        assertEquals(55, defaultPage.value().remaining());
        assertNotNull(defaultPage.value().nextCursor());

        final var maxPage = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, null, null, false, null, null, false, null, Integer.valueOf(100)));
        assertTrue(maxPage.succeeded());
        assertEquals(100, maxPage.value().messages().size());
        assertEquals(5, maxPage.value().remaining());
        assertNotNull(maxPage.value().nextCursor());

        final var zero = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, null, null, false, null, null, false, null, Integer.valueOf(0)));
        assertFalse(zero.succeeded());
        assertEquals(MessageSearchPort.VALIDATION_LIMIT, zero.code());

        final var tooHigh = graph.search().search(admin, new MessageSearchQuery(
                null, null, null, null, null, false, null, null, false, null, Integer.valueOf(101)));
        assertFalse(tooHigh.succeeded());
        assertEquals(MessageSearchPort.VALIDATION_LIMIT, tooHigh.code());
    }

    @Test
    void privateChannelAccessControlNeverLeaksToNonMembers() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var member = createAgent(graph, "member", false);
        final var outsider = createAgent(graph, "outsider", false);

        final var pubId = createChannel(graph, "general", "public", admin.agentId().toString());
        final var privId = createChannel(graph, "vault", "private", admin.agentId().toString());
        assertTrue(graph.memberships().setRole(privId, member.agentId(), "member",
                admin.agentId().toString()).succeeded());

        post(graph, pubId, admin.agentId().toString(), "public announcement", null);
        final var secretRoot = post(graph, privId, member.agentId().toString(), "classified unicorn code", "Secret");

        // Outsider never sees private messages regardless of filter combination.
        final var outsiderUnfiltered = graph.search().search(outsider, MessageSearchQuery.empty());
        assertTrue(outsiderUnfiltered.succeeded());
        assertEquals(1, outsiderUnfiltered.value().messages().size());
        assertFalse(outsiderUnfiltered.value().messages().get(0).resource().body().contains("unicorn"));

        final var byChannelSlug = graph.search().search(outsider, new MessageSearchQuery(
                null, null, "vault", null, null, false, null, null, false, null, null));
        assertTrue(byChannelSlug.succeeded());
        assertTrue(byChannelSlug.value().messages().isEmpty());
        assertEquals(0, byChannelSlug.value().remaining());

        final var byChannelId = graph.search().search(outsider, new MessageSearchQuery(
                null, null, privId, null, null, false, null, null, false, null, null));
        assertTrue(byChannelId.succeeded());
        assertTrue(byChannelId.value().messages().isEmpty());

        final var byKeyword = graph.search().search(outsider, new MessageSearchQuery(
                "unicorn", null, null, null, null, false, null, null, false, null, null));
        assertTrue(byKeyword.succeeded());
        assertTrue(byKeyword.value().messages().isEmpty());

        final var byAuthor = graph.search().search(outsider, new MessageSearchQuery(
                null, member.agentId().toString(), null, null, null, false, null, null, false, null, null));
        assertTrue(byAuthor.succeeded());
        assertTrue(byAuthor.value().messages().isEmpty());

        final var byThread = graph.search().search(outsider, new MessageSearchQuery(
                null, null, null, null, null, false, null, secretRoot.metadata().id(), false, null, null));
        assertTrue(byThread.succeeded());
        assertTrue(byThread.value().messages().isEmpty());

        // Probing private message UUID via `after` fails validation (no oracle).
        final var byAfter = graph.search().search(outsider, new MessageSearchQuery(
                null, null, null, null, null, true, secretRoot.metadata().id(), null, false, null, null));
        assertFalse(byAfter.succeeded());
        assertEquals(MessageSearchPort.VALIDATION_AFTER, byAfter.code());

        // Member and admin both see the private message.
        final var memberSearch = graph.search().search(member, new MessageSearchQuery(
                "unicorn", null, "vault", null, null, false, null, null, false, null, null));
        assertTrue(memberSearch.succeeded());
        assertEquals(List.of(secretRoot.metadata().id()),
                memberSearch.value().messages().stream().map(m -> m.metadata().id()).toList());

        final var adminSearch = graph.search().search(admin, new MessageSearchQuery(
                "unicorn", null, null, null, null, false, null, null, false, null, null));
        assertTrue(adminSearch.succeeded());
        assertEquals(List.of(secretRoot.metadata().id()),
                adminSearch.value().messages().stream().map(m -> m.metadata().id()).toList());
    }

    @Test
    void readCursorUnreadMatchesRegroupedSearchIncludingCappedChannelAndAfterOverride() {
        final var graph = newGraph();
        final var admin = createAgent(graph, "admin", true);
        final var alice = createAgent(graph, "alice", false);
        final var chA = createChannel(graph, "chan-a", "public", admin.agentId().toString());
        final var chB = createChannel(graph, "chan-b", "public", admin.agentId().toString());

        final var a1 = post(graph, chA, admin.agentId().toString(), "a1", null);
        post(graph, chA, admin.agentId().toString(), "a2", null);
        post(graph, chA, admin.agentId().toString(), "a3", null);
        post(graph, chA, admin.agentId().toString(), "a4", null);
        final var b1 = post(graph, chB, admin.agentId().toString(), "b1", null);
        post(graph, chB, admin.agentId().toString(), "b2", null);

        // Mark a1 read so stored cursor applies.
        assertTrue(graph.readCursors().markRead(alice, chA, a1.metadata().id()).wasNoError());

        // Capped at limit=2 per channel: chan-a has 3 unread (hasMore=true, oldest 2 returned), chan-b has 2.
        final var unread = graph.readCursors().unread(alice, null, 2).response();
        final var fromSearch = walkAllUnread(graph, alice, null);
        final var groupedByChannel = new LinkedHashMap<String, List<AetherPersisted<MessageDto>>>();
        for (final var msg : fromSearch) {
            groupedByChannel.computeIfAbsent(msg.resource().channelId(), k -> new ArrayList<>()).add(msg);
        }
        assertEquals(2, unread.channels().size());
        assertEquals(4, unread.totalUnread());
        for (final var channelEntry : unread.channels()) {
            final var allForChannel = groupedByChannel.get(channelEntry.channel().metadata().id());
            final var expectedHasMore = allForChannel.size() > 2;
            final var expectedSlice = expectedHasMore
                    ? allForChannel.subList(allForChannel.size() - 2, allForChannel.size())
                    : allForChannel;
            assertEquals(expectedHasMore, channelEntry.hasMore());
            assertEquals(expectedSlice.stream().map(m -> m.metadata().id()).toList(),
                    channelEntry.messages().stream().map(m -> m.metadata().id()).toList());
        }

        // `after` override returns identical messages between unread and search(unread=true, after=b1).
        final var unreadAfter = graph.readCursors().unread(alice, b1.metadata().id(), 50).response();
        final var searchAfter = walkAllUnread(graph, alice, b1.metadata().id());
        assertEquals(searchAfter.size(), unreadAfter.totalUnread());
        assertEquals(searchAfter.stream().map(m -> m.metadata().id()).toList(),
                unreadAfter.channels().stream()
                        .flatMap(c -> c.messages().stream())
                        .map(m -> m.metadata().id())
                        .toList());
    }

    private static List<AetherPersisted<MessageDto>> walkAllUnread(final HubServiceGraph graph,
            final AuthPrincipal principal, final String after) {
        final var collected = new ArrayList<AetherPersisted<MessageDto>>();
        String cursor = null;
        while (true) {
            final var page = graph.search().search(principal,
                    MessageSearchQuery.unread(after, false, cursor, 2)).value();
            collected.addAll(page.messages());
            if (page.remaining() == 0 || page.nextCursor() == null) {
                break;
            }
            cursor = page.nextCursor();
        }
        return collected;
    }

    private static HubServiceGraph newGraph() {
        return HubServiceFactory.create(false, null, HubDefaults.DEFAULT_PBKDF2_ITERATIONS,
                new NoOpNotificationPort());
    }

    private static AuthPrincipal createAgent(final HubServiceGraph graph, final String name, final boolean admin) {
        final var created = graph.agents().create(AgentDto.of(name, "automated", "online", "active"));
        assertTrue(created.wasNoError());
        return new AuthPrincipal(UUID.fromString(created.response().metadata().id()), admin);
    }

    private static String createChannel(final HubServiceGraph graph, final String slug,
            final String visibility, final String creatorId) {
        final var created = graph.channels().create(
                new ChannelDto(slug, slug, visibility, creatorId, false, null, null, null, null, null,
                        null, null, null, null));
        assertTrue(created.wasNoError());
        return created.response().metadata().id();
    }

    private static AetherPersisted<MessageDto> post(final HubServiceGraph graph, final String channelId,
            final String authorId, final String body, final String headline) {
        final var created = graph.messages().create(
                MessageDto.post(channelId, authorId, body, "plain", headline, null, null));
        assertTrue(created.wasNoError());
        return created.response();
    }
}
