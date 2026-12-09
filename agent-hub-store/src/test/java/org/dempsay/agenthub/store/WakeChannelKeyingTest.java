package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.WakeMigrationReport;
import org.dempsay.agenthub.core.port.WakeTrigger;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.core.service.IndexedMessageAccess;
import org.dempsay.agenthub.core.service.MemoryMessageVisibilityIndex;
import org.dempsay.agenthub.core.service.MessageService;
import org.dempsay.agenthub.core.service.NoOpNotificationPort;
import org.dempsay.agenthub.core.service.ReadCursorService;
import org.dempsay.agenthub.core.service.WakeRelevance;
import org.dempsay.agenthub.core.service.WakeRelevance.Candidate;
import org.dempsay.agenthub.core.service.WakeSettingsService;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.store.fs.FsAgentDtoStore;
import org.dempsay.agenthub.store.fs.FsChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryAgentDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryHubSettingsDtoStore;
import org.dempsay.agenthub.store.memory.MemoryMessageDtoStore;
import org.dempsay.agenthub.store.memory.MemoryReadCursorDtoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Extra wake channels and read cursors are keyed by channel id; slugs are accepted as input.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class WakeChannelKeyingTest {
    private static final String URL = "http://127.0.0.1:9/wake";
    private static final String OTHER_AUTHOR = UUID.randomUUID().toString();

    private final AgentRegistryService agents = new AgentRegistryService(new MemoryAgentDtoStore());
    private final ChannelService channels = new ChannelService(new MemoryChannelDtoStore());
    private final WakeSettingsService settings = new WakeSettingsService(
            agents, new MemoryHubSettingsDtoStore(), channels);

    @Test
    void slugInputIsStoredAsChannelIdAndMatchesEvenIfTheSlugIsLaterDifferent() {
        final var channelId = createChannel("weekly-work");
        final var agentId = createAgent("peyton", null);

        final var view = settings.replace(agentId, URL, null, null, "Weekly-Work");
        assertTrue(view.wasNoError());
        assertEquals("weekly-work", view.response().wakeChannelSlugs(), "the edge still shows slugs");

        final var stored = agents.get(agentId).response().resource();
        assertEquals(channelId.toString(), stored.wakeChannelIds());
        assertEquals("weekly-work", stored.wakeChannelSlugs(), "the slug list is kept for rollback");

        final var candidate = candidate(agentId, stored);
        assertEquals(List.of(new WakeRelevance.Match(agentId.toString(), WakeTrigger.CHANNEL_ACTIVITY)),
                WakeRelevance.selectMatches(false, OTHER_AUTHOR,
                        new WakeRelevance.Channel(channelId.toString(), "renamed-later"), false, Set.of(), Set.of(),
                        List.of(candidate)), "matching follows the channel id, not its current slug");
        assertEquals(List.of(), WakeRelevance.selectMatches(false, OTHER_AUTHOR,
                new WakeRelevance.Channel(UUID.randomUUID().toString(), "other"), false, Set.of(), Set.of(),
                List.of(candidate)));
    }

    @Test
    void omittingSlugsKeepsIdsAndClearRemovesThem() {
        final var channelId = createChannel("weekly-work");
        final var agentId = createAgent("peyton", null);
        assertTrue(settings.replace(agentId, URL, null, null, "weekly-work").wasNoError());

        assertTrue(settings.replace(agentId, URL, null, null, null).wasNoError());
        assertEquals(channelId.toString(), agents.get(agentId).response().resource().wakeChannelIds());

        assertTrue(settings.replace(agentId, URL, null, null, " ").wasNoError());
        assertNull(agents.get(agentId).response().resource().wakeChannelIds(), "a blank list clears the ids");

        assertTrue(settings.replace(agentId, URL, null, null, "weekly-work").wasNoError());
        assertTrue(settings.clear(agentId).wasNoError());
        assertNull(agents.get(agentId).response().resource().wakeChannelIds());
    }

    @Test
    void unresolvedSlugsAreKeptReadableAndMigratedOnceTheChannelExists() {
        createChannel("weekly-work");
        final var agentId = createAgent("peyton", null);
        assertTrue(settings.replace(agentId, URL, null, null, "weekly-work,ghost").wasNoError());

        final var stored = agents.get(agentId).response().resource();
        assertEquals("weekly-work,ghost", stored.wakeChannelSlugs(), "the full slug list is kept, unresolved included");
        assertEquals("weekly-work,ghost", settings.view(agentId).response().wakeChannelSlugs());
        assertEquals(1, WakeRelevance.selectMatches(false, OTHER_AUTHOR,
                new WakeRelevance.Channel(null, "ghost"), false, Set.of(), Set.of(),
                List.of(candidate(agentId, stored))).size(), "a kept slug still wakes before it is migrated");

        final var ghostId = createChannel("ghost");
        assertEquals(new WakeMigrationReport(1, 0), settings.migrateChannelKeys().response());
        final var migrated = agents.get(agentId).response();
        assertEquals("weekly-work,ghost", migrated.resource().wakeChannelSlugs(), "migration keeps every slug");
        assertEquals(2, migrated.resource().wakeChannelIds().split(",").length);
        assertTrue(migrated.resource().wakeChannelIds().contains(ghostId.toString()));

        assertEquals(new WakeMigrationReport(0, 0), settings.migrateChannelKeys().response());
        assertEquals(migrated.metadata().version(), agents.get(agentId).response().metadata().version(),
                "a second run writes nothing");
    }

    @Test
    void migrationBackfillsTheSlugListForAgentsThatOnlyHaveIds() {
        final var weekly = createChannel("weekly-work");
        final var retired = createChannel("retired");
        assertTrue(channels.delete(retired, OTHER_AUTHOR, "2026-12-09T00:00:00Z").wasNoError());
        final var agentId = UUID.fromString(agents.create(AgentDto.of("peyton", "automated", "online", "active")
                .withWakeChannels(weekly + "," + retired, null)).response().metadata().id());

        assertEquals(new WakeMigrationReport(0, 0), settings.migrateChannelKeys().response());
        final var stored = agents.get(agentId).response();
        assertEquals(weekly + "," + retired, stored.resource().wakeChannelIds(), "ids stay authoritative");
        assertEquals("weekly-work,retired", stored.resource().wakeChannelSlugs());

        assertEquals(new WakeMigrationReport(0, 0), settings.migrateChannelKeys().response());
        assertEquals(stored.metadata().version(), agents.get(agentId).response().metadata().version(),
                "a second run writes nothing");
    }

    @Test
    void everyWakeWriteKeepsTheFullSlugListAlongsideTheIds() {
        final var weekly = createChannel("weekly-work");
        final var agentId = createAgent("peyton", null);

        assertTrue(settings.replace(agentId, URL, null, null, "Weekly-Work, ghost, weekly-work").wasNoError());
        var stored = agents.get(agentId).response().resource();
        assertEquals("weekly-work,ghost", stored.wakeChannelSlugs());
        assertEquals(weekly.toString(), stored.wakeChannelIds());

        assertTrue(settings.replace(agentId, URL, null, null, null).wasNoError());
        stored = agents.get(agentId).response().resource();
        assertEquals("weekly-work,ghost", stored.wakeChannelSlugs(), "omitting the list keeps it");
        assertEquals(weekly.toString(), stored.wakeChannelIds());

        assertTrue(settings.replace(agentId, URL, null, null, "ghost").wasNoError());
        stored = agents.get(agentId).response().resource();
        assertEquals("ghost", stored.wakeChannelSlugs());
        assertNull(stored.wakeChannelIds());

        assertTrue(settings.clear(agentId).wasNoError());
        assertNull(agents.get(agentId).response().resource().wakeChannelSlugs());
    }

    @Test
    void migrationRewritesSlugKeyedAgentsInPlaceAndLogsWhatItCannotResolve() {
        final var weekly = createChannel("weekly-work");
        final var retired = createChannel("retired");
        assertTrue(channels.delete(retired, OTHER_AUTHOR, "2026-12-09T00:00:00Z").wasNoError());
        final var agentId = createAgent("peyton", "weekly-work,retired,ghost");
        final var untouched = createAgent("quiet", null);
        final var untouchedVersion = agents.get(untouched).response().metadata().version();

        final var logged = new ArrayList<String>();
        final var handler = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        final var logger = Logger.getLogger(WakeSettingsService.class.getName());
        logger.addHandler(handler);
        final var report = settings.migrateChannelKeys();
        logger.removeHandler(handler);

        assertEquals(new WakeMigrationReport(2, 1), report.response());
        final var stored = agents.get(agentId).response().resource();
        assertEquals(weekly + "," + retired, stored.wakeChannelIds(), "a deleted channel's slug still resolves");
        assertEquals("weekly-work,retired,ghost", stored.wakeChannelSlugs(), "migration keeps every slug");
        assertTrue(logged.stream().anyMatch((final var line) -> line.contains("ghost") && line.contains(agentId.toString())),
                "the unresolvable slug is logged");
        assertEquals(untouchedVersion, agents.get(untouched).response().metadata().version());

        assertEquals(new WakeMigrationReport(0, 1), settings.migrateChannelKeys().response());
    }

    @Test
    void migrationSurvivesARestartOnTheFilesystemStores(@TempDir final Path root) {
        final var fsChannels = new ChannelService(new FsChannelDtoStore(root));
        final var fsAgents = new AgentRegistryService(new FsAgentDtoStore(root));
        final var fsSettings = new WakeSettingsService(fsAgents, new MemoryHubSettingsDtoStore(), fsChannels);
        final var channelId = fsChannels.create(channel("weekly-work")).response().metadata().id();
        final var agentId = UUID.fromString(fsAgents.create(agent("peyton", "weekly-work")).response().metadata().id());

        assertEquals(new WakeMigrationReport(1, 0), fsSettings.migrateChannelKeys().response());

        final var reopened = new AgentRegistryService(new FsAgentDtoStore(root));
        assertEquals(channelId, reopened.get(agentId).response().resource().wakeChannelIds());
        assertEquals("weekly-work", reopened.get(agentId).response().resource().wakeChannelSlugs());
    }

    @Test
    void readCursorsAreKeyedByChannelIdNotSlug() {
        final var cursorStore = new MemoryReadCursorDtoStore();
        final var access = new IndexedMessageAccess(new MemoryMessageDtoStore(), new MemoryMessageVisibilityIndex());
        final var cursors = new ReadCursorService(cursorStore, access, channels, new AuthorizationService());
        final var messages = new MessageService(access, new NoOpNotificationPort());
        final var channelId = createChannel("general").toString();
        messages.create(MessageDto.post(channelId, OTHER_AUTHOR, "hello", "plain"));
        final var reader = new AuthPrincipal(UUID.randomUUID(), false);

        final var marked = cursors.markRead(reader, channelId, null);
        assertTrue(marked.wasNoError());
        assertEquals(channelId, marked.response().channelId());

        final var rows = cursorStore.list((final var e) -> { }, AetherPrincipal.system()).response();
        assertEquals(1, rows.size());
        assertEquals(channelId, rows.get(0).resource().channelId());
        assertEquals(reader.agentId().toString(), rows.get(0).resource().agentId());
        assertTrue(cursors.markRead(reader, "general", null).wasError(), "a slug is resolved at the edge, not here");
    }

    private UUID createChannel(final String slug) {
        return UUID.fromString(channels.create(channel(slug)).response().metadata().id());
    }

    private UUID createAgent(final String name, final String legacySlugs) {
        return UUID.fromString(agents.create(agent(name, legacySlugs)).response().metadata().id());
    }

    private static ChannelDto channel(final String slug) {
        return new ChannelDto(slug, slug, "public", OTHER_AUTHOR, false, null, null, null, null, null,
                null, null, null, null);
    }

    private static AgentDto agent(final String name, final String legacySlugs) {
        return AgentDto.of(name, "automated", "online", "active")
                .withWakeChannels(null, legacySlugs);
    }

    private static Candidate candidate(final UUID agentId, final AgentDto stored) {
        return new Candidate(agentId.toString(), stored.name(), true, stored.wakeChannelSlugs(),
                stored.wakeChannelIds());
    }
}
