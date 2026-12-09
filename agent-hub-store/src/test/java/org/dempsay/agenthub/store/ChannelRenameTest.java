package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.ChannelAccessService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.core.service.WakeSettingsService;
import org.dempsay.agenthub.store.fs.FsChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryAgentDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryHubSettingsDtoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Renaming a channel's slug: the id and every other field stay, the old slug stays reserved and resolves to the
 * channel, a taken slug is refused, wake lists follow, and all of it survives a restart.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelRenameTest {
    private static final String ADMIN = UUID.randomUUID().toString();
    private static final String WHEN = "2026-12-09T00:00:00Z";

    @Test
    void renameKeepsTheIdAndOtherFieldsAndTheOldSlugResolvesToTheChannel() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var id = create(channels, "ops");
        assertTrue(channels.archive(id, ADMIN, WHEN).succeeded());

        final var renamed = channels.rename(id, "operations", "Operations");
        assertTrue(renamed.succeeded(), renamed.message());
        assertEquals(id.toString(), renamed.value().metadata().id());
        assertEquals("operations", renamed.value().resource().slug());
        assertEquals("Operations", renamed.value().resource().name());
        assertEquals(List.of("ops"), renamed.value().resource().aliases());
        assertTrue(renamed.value().resource().isArchived(), "other state is untouched");
        assertEquals("public", renamed.value().resource().visibility());

        assertEquals(id.toString(), channels.getBySlug("operations").response().metadata().id());
        assertEquals(id.toString(), channels.getBySlug("ops").response().metadata().id());
        assertEquals(id.toString(), channels.getBySlugAny("ops").response().metadata().id());
        assertTrue(channels.getBySlug("never-used").wasError());
    }

    @Test
    void aSlugOnlyRenameKeepsTheDisplayNameAndEachRenameAddsOneAlias() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var id = create(channels, "ops");

        assertEquals("ops", channels.rename(id, "operations", null).value().resource().name());
        final var second = channels.rename(id, "operations-2", "  Ops Two  ");
        assertEquals("Ops Two", second.value().resource().name(), "the name is trimmed");
        assertEquals(List.of("ops", "operations"), second.value().resource().aliases());
        assertEquals(id.toString(), channels.getBySlug("ops").response().metadata().id());
        assertEquals(id.toString(), channels.getBySlug("operations").response().metadata().id());
    }

    @Test
    void anOldSlugIsReservedForeverAgainstNewChannelsAndOtherRenames() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var ops = create(channels, "ops");
        final var other = create(channels, "other");
        assertTrue(channels.rename(ops, "operations", null).succeeded());

        assertTrue(channels.create(channel("ops")).wasError(), "a new channel cannot take an old slug");
        assertTrue(channels.create(channel("operations")).wasError());
        assertEquals("CONFLICT", channels.rename(other, "ops", null).code(), "nor can a rename");
        assertEquals("CONFLICT", channels.rename(other, "operations", null).code());
        assertEquals("CONFLICT", channels.rename(ops, "ops", null).code(), "the channel's own old slug stays an alias");
        assertEquals("CONFLICT", channels.rename(ops, "operations", null).code(), "its current slug is a no-op");
        assertEquals("other", channels.get(other).response().resource().slug(), "a refusal changes nothing");
        assertTrue(channels.create(channel("unrelated")).wasNoError());
    }

    @Test
    void aDeletedOrArchivedChannelsSlugCannotBeTakenButThoseChannelsCanBeRenamed() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var archived = create(channels, "archived-one");
        final var deleted = create(channels, "deleted-one");
        final var mover = create(channels, "mover");
        assertTrue(channels.archive(archived, ADMIN, WHEN).succeeded());
        assertTrue(channels.delete(deleted, ADMIN, WHEN).wasNoError());

        assertEquals("CONFLICT", channels.rename(mover, "archived-one", null).code());
        assertEquals("CONFLICT", channels.rename(mover, "deleted-one", null).code());

        assertTrue(channels.rename(deleted, "gone", null).succeeded());
        assertTrue(channels.get(deleted).response().resource().isDeleted());
        assertTrue(channels.getBySlug("deleted-one").wasError(), "a deleted channel stays hidden under its old slug");
        assertEquals(deleted.toString(), channels.getBySlugAny("deleted-one").response().metadata().id());
        assertTrue(channels.rename(archived, "kept", null).succeeded());
        assertTrue(channels.getBySlug("archived-one").wasNoError(), "an archived channel still resolves");
    }

    @Test
    void badSlugsNamesAndUnknownChannelsAreRefused() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var id = create(channels, "ops");
        for (final var bad : new String[] {"", "Upper", "has_underscore", "-lead", "trail-", "a--b", "has space",
            "x".repeat(65)}) {
            assertEquals("VALIDATION", channels.rename(id, bad, null).code(), bad);
        }
        assertEquals("VALIDATION", channels.rename(id, null, null).code());
        assertEquals("VALIDATION", channels.rename(id, "fine", " ").code());
        assertEquals("VALIDATION", channels.rename(id, "fine", "n".repeat(101)).code());
        assertEquals("NOT_FOUND", channels.rename(UUID.randomUUID(), "fine", null).code());
        assertEquals("ops", channels.get(id).response().resource().slug());
        assertTrue(channels.rename(id, "x".repeat(64), null).succeeded(), "64 characters fit");
    }

    @Test
    void everyOtherChannelChangeKeepsTheAliases() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var id = create(channels, "ops");
        assertTrue(channels.rename(id, "operations", null).succeeded());

        assertTrue(channels.updateName(id, "New name").wasNoError());
        assertTrue(channels.updateAgentInstructions(id, "be kind").wasNoError());
        assertTrue(channels.updateVisibility(id, "private").succeeded());
        assertTrue(channels.archive(id, ADMIN, WHEN).succeeded());
        assertTrue(channels.unarchive(id).succeeded());
        assertTrue(channels.delete(id, ADMIN, WHEN).wasNoError());
        assertTrue(channels.restore(id, ADMIN, WHEN).succeeded());

        assertEquals(List.of("ops"), channels.get(id).response().resource().aliases());
        assertEquals(id.toString(), channels.getBySlug("ops").response().metadata().id());
    }

    @Test
    void accessChecksAcceptTheOldSlug() {
        final var agents = new AgentRegistryService(new MemoryAgentDtoStore());
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var access = new ChannelAccessService(channels, agents, new AuthorizationService());
        final var aliceId = UUID.fromString(agents.create(AgentDto.of("alice", "automated", "online", "active"))
                .response().metadata().id());
        final var id = create(channels, "ops");
        assertTrue(access.canBeWoken(aliceId, "ops"));

        assertTrue(channels.rename(id, "operations", null).succeeded());
        assertTrue(access.canBeWoken(aliceId, "ops"));
        assertTrue(access.canBeWoken(aliceId, "operations"));
        assertTrue(access.canRead(aliceId, id.toString()));
    }

    @Test
    void wakeListsFollowTheNewSlugAndOtherAgentsAreLeftAlone() {
        final var agents = new AgentRegistryService(new MemoryAgentDtoStore());
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var settings = new WakeSettingsService(agents, new MemoryHubSettingsDtoStore(), channels);
        final var id = create(channels, "ops");
        create(channels, "other");
        final var listing = UUID.fromString(agents.create(AgentDto.of("peyton", "automated", "online", "active"))
                .response().metadata().id());
        final var legacy = UUID.fromString(agents.create(AgentDto.of("lee", "automated", "online", "active")
                .withWakeChannels(null, "ops")).response().metadata().id());
        final var bystander = UUID.fromString(agents.create(AgentDto.of("sam", "automated", "online", "active"))
                .response().metadata().id());
        assertTrue(settings.replace(listing, "http://127.0.0.1:9/wake", null, null, "ops,other").wasNoError());
        final var bystanderVersion = agents.get(bystander).response().metadata().version();

        assertTrue(channels.rename(id, "operations", null).succeeded());
        assertEquals(2, settings.channelRenamed(id.toString(), "ops").response());

        final var listed = agents.get(listing).response().resource();
        assertEquals("operations,other", listed.wakeChannelSlugs());
        assertTrue(listed.wakeChannelIds().contains(id.toString()), "still keyed by id");
        assertEquals("operations,other", settings.view(listing).response().wakeChannelSlugs());
        final var old = agents.get(legacy).response().resource();
        assertEquals("operations", old.wakeChannelSlugs());
        assertEquals(id.toString(), old.wakeChannelIds(), "a slug-only entry gains the id");
        assertEquals(bystanderVersion, agents.get(bystander).response().metadata().version());
        assertNull(agents.get(bystander).response().resource().wakeChannelIds());

        assertEquals(0, settings.channelRenamed(id.toString(), "ops").response(), "a second run writes nothing");
        assertTrue(settings.replace(listing, "http://127.0.0.1:9/wake", null, null, "ops").wasNoError(),
                "an agent may still give the old slug");
        assertEquals("operations", settings.view(listing).response().wakeChannelSlugs());
        assertTrue(settings.channelRenamed(UUID.randomUUID().toString(), "ops").wasError());
    }

    @Test
    void aRenameAndItsAliasesSurviveARestart(@TempDir final Path root) {
        final var first = new ChannelService(new FsChannelDtoStore(root));
        final var id = create(first, "ops");
        assertTrue(first.rename(id, "operations", "Operations").succeeded());
        assertTrue(first.rename(id, "operations-2", null).succeeded());

        final var restarted = new ChannelService(new FsChannelDtoStore(root));
        final var found = restarted.getBySlug("ops").response();
        assertEquals(id.toString(), found.metadata().id());
        assertEquals("operations-2", found.resource().slug());
        assertEquals("Operations", found.resource().name());
        assertEquals(List.of("ops", "operations"), found.resource().aliases());
        assertEquals(id.toString(), restarted.getBySlug("operations").response().metadata().id());
        assertTrue(restarted.create(channel("ops")).wasError(), "a restart does not free an old slug");
        assertEquals("CONFLICT", restarted.rename(create(restarted, "fresh"), "operations", null).code());
        assertFalse(restarted.getBySlugAny("operations-2").wasError());
    }

    private static UUID create(final ChannelService channels, final String slug) {
        return UUID.fromString(channels.create(channel(slug)).response().metadata().id());
    }

    private static ChannelDto channel(final String slug) {
        return new ChannelDto(slug, slug, "public", ADMIN, false, null, null, null, null, null, null, null, null,
                null);
    }
}
