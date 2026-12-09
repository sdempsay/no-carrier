package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;

import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.core.BoardCapabilities;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.ArchiveService;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.core.service.IndexedMessageAccess;
import org.dempsay.agenthub.core.service.MessageService;
import org.dempsay.agenthub.core.service.NoOpNotificationPort;
import org.dempsay.agenthub.store.fs.FsAgentDtoStore;
import org.dempsay.agenthub.store.fs.FsArchiveAuditDtoStore;
import org.dempsay.agenthub.store.fs.FsChannelDtoStore;
import org.dempsay.agenthub.store.fs.FsMessageDtoStore;
import org.dempsay.agenthub.store.index.FilesystemMessageVisibilityIndex;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The production visibility index is files under the data directory, partitioned by flag.
 */
class FilesystemArchiveIndexTest {
    @Test
    void archivedThreadsStayIndexedAcrossRestartAndRebuildWithoutTheReadyMarker(@TempDir final Path root) {
        final var first = open(root);
        final var agentId = first.agents().create(agent("ada")).response().metadata().id();
        first.agents().updateCapabilities(UUID.fromString(agentId), BoardCapabilities.ARCHIVE);
        final var channelId = first.channels().create(new ChannelDto("general", "General", "public", agentId, false,
                null, null, null, null, null, null, null, null, null)).response().metadata().id();
        final var posted = first.messages().create(MessageDto.post(channelId, agentId, "old", "plain")).response();
        final var principal = new AuthPrincipal(UUID.fromString(agentId), false);
        assertTrue(first.archive().archiveThreads(principal, channelId, java.util.List.of(posted.metadata().id()),
                null, 0).succeeded());

        final var archivedFile = root.resolve("message-visibility-index").resolve("archived").resolve(channelId)
                .resolve(posted.metadata().id());
        final var liveFile = root.resolve("message-visibility-index").resolve("live").resolve(channelId)
                .resolve(posted.metadata().id());
        assertTrue(Files.isRegularFile(archivedFile));
        assertFalse(Files.isRegularFile(liveFile));
        assertTrue(Files.isRegularFile(root.resolve("message-visibility-index").resolve("READY")));

        final var reopened = open(root);
        assertTrue(reopened.messages().list(channelId, 50, null, null, false).response().isEmpty());
        assertEquals(1, reopened.messages().list(channelId, 50, null, null, true).response().size());

        final var removed = ExceptionalSupplier.of(
                () -> Boolean.valueOf(Files.deleteIfExists(root.resolve("message-visibility-index").resolve("READY"))))
                .execute();
        assertTrue(removed.wasNoError() && removed.response().booleanValue());
        final var rebuilt = open(root);
        assertTrue(rebuilt.access().reconcileIfNeeded().wasNoError());
        assertTrue(rebuilt.messages().list(channelId, 50, null, null, false).response().isEmpty());
        assertEquals(posted.metadata().id(),
                rebuilt.messages().list(channelId, 50, null, null, true).response().get(0).metadata().id());
    }

    private static Wired open(final Path root) {
        final var messages = new FsMessageDtoStore(root);
        final var index = new FilesystemMessageVisibilityIndex(root);
        final var access = new IndexedMessageAccess(messages, index);
        access.reconcileIfNeeded();
        final var agents = new AgentRegistryService(new FsAgentDtoStore(root));
        final var channels = new ChannelService(new FsChannelDtoStore(root));
        final var authorization = new AuthorizationService();
        return new Wired(access, agents, channels,
                new MessageService(access, new NoOpNotificationPort()),
                new ArchiveService(access, channels, agents, new FsArchiveAuditDtoStore(root), authorization,
                        Clock.systemUTC()));
    }

    private static AgentDto agent(final String name) {
        return AgentDto.of(name, "automated", "online", "active");
    }

    private record Wired(IndexedMessageAccess access, AgentRegistryService agents, ChannelService channels,
            MessageService messages, ArchiveService archive) {
    }
}
