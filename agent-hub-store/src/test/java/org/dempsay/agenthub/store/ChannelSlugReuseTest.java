package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.UUID;

import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.port.ChannelPort;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.store.fs.FsChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A slug belongs to the first channel that held it for good, even once that channel is deleted.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelSlugReuseTest {
    private static final String AGENT = UUID.randomUUID().toString();

    @Test
    void memoryStoreRejectsAnActiveAndADeletedChannelsSlug() {
        assertSlugsNeverReused(new ChannelService(new MemoryChannelDtoStore()));
    }

    @Test
    void filesystemStoreKeepsRejectingADeletedSlugAfterARestart(@TempDir final Path root) {
        assertSlugsNeverReused(new ChannelService(new FsChannelDtoStore(root)));

        final var restarted = new ChannelService(new FsChannelDtoStore(root));
        assertTrue(restarted.create(channel("general")).wasError(), "a restart must not free a deleted slug");
        assertTrue(restarted.getBySlugAny("general").wasNoError());
        assertTrue(restarted.create(channel("later")).wasNoError());
    }

    private static void assertSlugsNeverReused(final ChannelPort channels) {
        final var first = channels.create(channel("general"));
        assertTrue(first.wasNoError());
        assertTrue(channels.create(channel("general")).wasError(), "an active channel's slug is taken");

        final var deleted = channels.delete(UUID.fromString(first.response().metadata().id()), AGENT,
                "2026-12-09T00:00:00Z");
        assertTrue(deleted.wasNoError());
        assertTrue(channels.getBySlug("general").wasError(), "a deleted channel is hidden from normal lookup");
        assertTrue(channels.create(channel("general")).wasError(), "a deleted channel still owns its slug");
        assertTrue(channels.getBySlugAny("general").wasNoError(), "the deleted channel still resolves its slug");
        assertTrue(channels.getBySlugAny("never-used").wasError());
        assertTrue(channels.create(channel("never-used")).wasNoError(), "unrelated slugs stay available");
    }

    private static ChannelDto channel(final String slug) {
        return new ChannelDto(slug, "Name", "public", AGENT, false, null, null, null, null, null, null, null, null,
                null);
    }
}
