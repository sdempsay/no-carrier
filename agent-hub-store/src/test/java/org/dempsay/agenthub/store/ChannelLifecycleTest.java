package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.UUID;

import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.store.fs.FsChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Archive, unarchive, delete, and restore on the channel port: each is soft and undoable, none frees a slug, and the
 * state survives a restart.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelLifecycleTest {
    private static final String ADMIN = UUID.randomUUID().toString();
    private static final String AT = "2026-12-09T00:00:00Z";

    @Test
    void archiveAndUnarchiveHideAndShowAChannelWithoutFreeingItsSlug() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var id = UUID.fromString(channels.create(channel("general", "public")).response().metadata().id());

        final var archived = channels.archive(id, ADMIN, AT);
        assertTrue(archived.succeeded());
        assertTrue(archived.value().resource().isArchived());
        assertEquals(ADMIN, archived.value().resource().archivedByAgentId());
        assertEquals(AT, archived.value().resource().archivedAt());
        assertTrue(channels.listPublic().response().isEmpty());
        assertTrue(channels.listActive().response().isEmpty());
        assertEquals(1, channels.listArchived().response().size());
        assertTrue(channels.getBySlug("general").wasNoError(), "an archived channel still resolves, read-only");
        assertTrue(channels.create(channel("general", "public")).wasError(), "the slug stays taken");
        assertEquals("CONFLICT", channels.archive(id, ADMIN, AT).code());

        final var unarchived = channels.unarchive(id);
        assertTrue(unarchived.succeeded());
        assertFalse(unarchived.value().resource().isArchived());
        assertNull(unarchived.value().resource().archivedAt());
        assertNull(unarchived.value().resource().archivedByAgentId());
        assertEquals(1, channels.listPublic().response().size());
        assertTrue(channels.listArchived().response().isEmpty());
        assertEquals("CONFLICT", channels.unarchive(id).code());
    }

    @Test
    void deleteAndRestoreKeepTheArchiveStateAndTheSlug() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var id = UUID.fromString(channels.create(channel("general", "private")).response().metadata().id());
        assertTrue(channels.archive(id, ADMIN, AT).succeeded());

        assertTrue(channels.delete(id, ADMIN, AT).wasNoError());
        assertEquals("CONFLICT", channels.archive(id, ADMIN, AT).code(), "a deleted channel is not archived");
        assertEquals("CONFLICT", channels.unarchive(id).code());
        assertTrue(channels.listArchived().response().isEmpty(), "deleted channels are not listed as archived");
        assertTrue(channels.getBySlug("general").wasError());
        assertTrue(channels.getBySlugAny("general").wasNoError());
        assertTrue(channels.create(channel("general", "public")).wasError());

        final var restored = channels.restore(id, ADMIN, AT);
        assertTrue(restored.succeeded());
        final var body = restored.value().resource();
        assertFalse(body.isDeleted());
        assertNull(body.deletedAt());
        assertEquals(AT, body.restoredAt());
        assertEquals(ADMIN, body.restoredByAgentId());
        assertTrue(body.isArchived(), "restore brings back the archive state it found");
        assertEquals("CONFLICT", channels.restore(id, ADMIN, AT).code());
    }

    @Test
    void renamesKeepTheArchiveState() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var id = UUID.fromString(channels.create(channel("general", "public")).response().metadata().id());
        assertTrue(channels.archive(id, ADMIN, AT).succeeded());

        assertTrue(channels.updateName(id, "Renamed").wasNoError());
        assertTrue(channels.updateAgentInstructions(id, "be kind").wasNoError());
        assertTrue(channels.get(id).response().resource().isArchived());
        assertEquals("NOT_FOUND", channels.archive(UUID.randomUUID(), ADMIN, AT).code());
    }

    @Test
    void channelStateSurvivesARestart(@TempDir final Path root) {
        final var first = new ChannelService(new FsChannelDtoStore(root));
        final var archivedId = UUID.fromString(first.create(channel("archived", "public")).response().metadata().id());
        final var deletedId = UUID.fromString(first.create(channel("deleted", "public")).response().metadata().id());
        first.create(channel("live", "public"));
        assertTrue(first.archive(archivedId, ADMIN, AT).succeeded());
        assertTrue(first.delete(deletedId, ADMIN, AT).wasNoError());

        final var restarted = new ChannelService(new FsChannelDtoStore(root));
        assertTrue(restarted.get(archivedId).response().resource().isArchived());
        assertTrue(restarted.get(deletedId).response().resource().isDeleted());
        assertEquals(1, restarted.listPublic().response().size());
        assertEquals("live", restarted.listPublic().response().get(0).resource().slug());
        assertEquals(1, restarted.listArchived().response().size());
        assertTrue(restarted.create(channel("archived", "public")).wasError());
        assertTrue(restarted.create(channel("deleted", "public")).wasError());

        assertTrue(restarted.unarchive(archivedId).succeeded());
        assertTrue(restarted.restore(deletedId, ADMIN, AT).succeeded());
        assertEquals(3, restarted.listPublic().response().size());
    }

    private static ChannelDto channel(final String slug, final String visibility) {
        return new ChannelDto(slug, slug, visibility, ADMIN, false, null, null, null, null, null, null, null, null,
                null);
    }
}
