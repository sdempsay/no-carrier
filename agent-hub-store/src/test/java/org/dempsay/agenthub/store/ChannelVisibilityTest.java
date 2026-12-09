package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.UUID;

import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.BootstrapCredentialService;
import org.dempsay.agenthub.core.service.ChannelAccessService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.store.fs.FsChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryAgentDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Visibility changes on the channel port: they are atomic with the stored channel, leave everything else alone,
 * are followed by {@link ChannelAccessService} on the very next call, and survive a restart.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelVisibilityTest {
    private static final String ADMIN = UUID.randomUUID().toString();

    @Test
    void visibilityChangesBothWaysKeepEverythingElseAndRefuseANoOp() {
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var id = UUID.fromString(channels.create(channel("ops", "public")).response().metadata().id());
        assertTrue(channels.archive(id, ADMIN, "2026-12-09T00:00:00Z").succeeded());

        final var closed = channels.updateVisibility(id, "private");
        assertTrue(closed.succeeded());
        assertEquals("private", closed.value().resource().visibility());
        assertEquals("ops", closed.value().resource().slug());
        assertTrue(closed.value().resource().isArchived(), "other state is untouched");
        assertEquals("CONFLICT", channels.updateVisibility(id, "private").code());
        assertTrue(channels.listPublic().response().isEmpty());

        assertTrue(channels.updateVisibility(id, "public").succeeded());
        assertEquals("CONFLICT", channels.updateVisibility(id, "public").code());
        assertEquals("NOT_FOUND", channels.updateVisibility(UUID.randomUUID(), "private").code());
    }

    @Test
    void accessFollowsTheStoredVisibilityOnTheNextCall() {
        final var agents = new AgentRegistryService(new MemoryAgentDtoStore());
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var access = new ChannelAccessService(channels, agents, new AuthorizationService());
        final var adminId = UUID.fromString(agents.create(AgentDto.of(BootstrapCredentialService.ADMIN_NAME,
                "automated", "online", "active")).response().metadata().id());
        final var aliceId = UUID.fromString(agents.create(AgentDto.of("alice", "automated", "online", "active"))
                .response().metadata().id());
        final var channelId = channels.create(channel("ops", "private")).response().metadata().id();
        assertFalse(access.canRead(aliceId, channelId));
        assertFalse(access.canPost(aliceId, channelId));
        assertFalse(access.canBeWoken(aliceId, "ops"));

        assertTrue(channels.updateVisibility(UUID.fromString(channelId), "public").succeeded());
        assertTrue(access.canRead(aliceId, channelId));
        assertTrue(access.canPost(aliceId, channelId));
        assertTrue(access.canBeWoken(aliceId, "ops"));

        assertTrue(channels.updateVisibility(UUID.fromString(channelId), "private").succeeded());
        assertFalse(access.canRead(aliceId, channelId));
        assertFalse(access.canPost(aliceId, channelId));
        assertFalse(access.canBeWoken(aliceId, "ops"));
        assertTrue(access.canRead(adminId, channelId), "administrators keep access");
    }

    @Test
    void visibilitySurvivesARestart(@TempDir final Path root) {
        final var first = new ChannelService(new FsChannelDtoStore(root));
        final var closedId = UUID.fromString(first.create(channel("closed", "public")).response().metadata().id());
        final var openedId = UUID.fromString(first.create(channel("opened", "private")).response().metadata().id());
        assertTrue(first.updateVisibility(closedId, "private").succeeded());
        assertTrue(first.updateVisibility(openedId, "public").succeeded());

        final var restarted = new ChannelService(new FsChannelDtoStore(root));
        assertEquals("private", restarted.get(closedId).response().resource().visibility());
        assertEquals("public", restarted.get(openedId).response().resource().visibility());
        assertEquals(1, restarted.listPublic().response().size());
        assertEquals("opened", restarted.listPublic().response().get(0).resource().slug());
    }

    private static ChannelDto channel(final String slug, final String visibility) {
        return new ChannelDto(slug, slug, visibility, ADMIN, false, null, null, null, null, null, null, null, null,
                null);
    }
}
