package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.BootstrapCredentialService;
import org.dempsay.agenthub.core.service.ChannelAccessService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.core.service.IndexedMessageAccess;
import org.dempsay.agenthub.core.service.MemoryMessageVisibilityIndex;
import org.dempsay.agenthub.core.service.MessageService;
import org.dempsay.agenthub.core.service.NoOpNotificationPort;
import org.dempsay.agenthub.core.service.ReadCursorService;
import org.dempsay.agenthub.store.memory.MemoryAgentDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryMessageDtoStore;
import org.dempsay.agenthub.store.memory.MemoryReadCursorDtoStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Read, post, and wake decisions follow the channel and agent as they are now, not as they were when
 * a membership, wake list, or earlier read was set up.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelAccessRecheckTest {
    private MemoryChannelDtoStore channelStore;
    private AgentRegistryService agents;
    private ChannelService channels;
    private ChannelAccessService access;
    private MessageService messages;
    private ReadCursorService cursors;
    private UUID adminId;
    private UUID aliceId;
    private String channelId;

    @BeforeEach
    void setUp() {
        channelStore = new MemoryChannelDtoStore();
        agents = new AgentRegistryService(new MemoryAgentDtoStore());
        channels = new ChannelService(channelStore);
        final var authorization = new AuthorizationService();
        access = new ChannelAccessService(channels, agents, authorization);
        final var indexed = new IndexedMessageAccess(new MemoryMessageDtoStore(), new MemoryMessageVisibilityIndex());
        messages = new MessageService(indexed, new NoOpNotificationPort());
        cursors = new ReadCursorService(new MemoryReadCursorDtoStore(), indexed, channels, authorization);

        adminId = createAgent(BootstrapCredentialService.ADMIN_NAME);
        aliceId = createAgent("alice");
        channelId = channels.create(new ChannelDto("general", "General", "public", adminId.toString(), false, null,
                null, null, null, null, null, null, null, null)).response().metadata().id();
        messages.create(MessageDto.post(channelId, adminId.toString(), "hello", "plain"));
    }

    @Test
    void makingAChannelPrivateRevokesReadPostWakeUnreadAndMarkReadAtOnce() {
        final var alice = new AuthPrincipal(aliceId, false);
        assertTrue(access.canRead(aliceId, channelId));
        assertTrue(access.canPost(aliceId, channelId));
        assertTrue(access.canBeWoken(aliceId, "general"));
        assertEquals(1, cursors.unread(alice, null, 50).response().totalUnread());
        assertTrue(cursors.markRead(alice, channelId, null).wasNoError());

        setVisibility("private");

        assertFalse(access.canRead(aliceId, channelId));
        assertFalse(access.canPost(aliceId, channelId));
        assertFalse(access.canBeWoken(aliceId, "general"));
        assertEquals(0, cursors.unread(alice, "1970-01-01T00:00:00Z", 50).response().totalUnread(),
                "an explicit after bound does not reopen a private channel");
        assertTrue(cursors.markRead(alice, channelId, null).wasError());
        assertTrue(access.canRead(adminId, channelId), "administrators keep access");
        assertTrue(access.canPost(adminId, channelId));

        setVisibility("public");
        assertTrue(access.canRead(aliceId, channelId), "access follows the channel back again");
    }

    @Test
    void aSuspendedOrRevokedAgentLosesEveryChannelAtOnce() {
        assertTrue(access.canRead(aliceId, channelId));

        assertTrue(agents.updateLifecycle(aliceId, "suspended").wasNoError());
        assertFalse(access.canRead(aliceId, channelId));
        assertFalse(access.canPost(aliceId, channelId));
        assertFalse(access.canBeWoken(aliceId, "general"));

        assertTrue(agents.updateLifecycle(aliceId, "active").wasNoError());
        assertTrue(access.canRead(aliceId, channelId));

        assertTrue(agents.updateLifecycle(aliceId, "revoked").wasNoError());
        assertFalse(access.canRead(aliceId, channelId));
    }

    @Test
    void aDeletedChannelIsFrozenAndStopsWakingButStaysReadable() {
        assertTrue(channels.delete(UUID.fromString(channelId), adminId.toString(), "2026-12-09T00:00:00Z")
                .wasNoError());

        assertTrue(access.canRead(aliceId, channelId), "history of a public channel stays readable");
        assertFalse(access.canPost(aliceId, channelId), "a deleted channel accepts no new messages");
        assertFalse(access.canBeWoken(aliceId, "general"));
    }

    @Test
    void unknownAgentsChannelsAndMalformedIdsAreDenied() {
        assertFalse(access.canRead(UUID.randomUUID(), channelId));
        assertFalse(access.canRead(aliceId, UUID.randomUUID().toString()));
        assertFalse(access.canRead(aliceId, "general"));
        assertFalse(access.canRead(null, channelId));
        assertFalse(access.canBeWoken(aliceId, "no-such-channel"));
        assertFalse(access.canBeWoken(aliceId, " "));
    }

    private UUID createAgent(final String name) {
        return UUID.fromString(
                agents.create(AgentDto.of(name, "automated", "online", "active")).response().metadata().id());
    }

    private void setVisibility(final String visibility) {
        final var current = channelStore.read((final var e) -> { }, AetherPrincipal.system(), channelId).response();
        final var body = current.resource();
        final var updated = channelStore.update((final var e) -> { }, AetherPrincipal.system(), channelId, new ChannelDto(
                body.slug(), body.name(), visibility, body.createdByAgentId(), body.deleted(), body.deletedAt(),
                body.deletedByAgentId(), body.restoredAt(), body.restoredByAgentId(), body.agentInstructions(),
                body.archived(), body.archivedAt(), body.archivedByAgentId(), body.previousSlugs()),
                current.metadata().version(), UpdateOptions.defaults());
        assertTrue(updated.wasNoError());
    }
}
