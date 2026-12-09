package org.dempsay.agenthub.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.UUID;

import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.ChannelAccessService;
import org.dempsay.agenthub.core.service.ChannelMembershipService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.store.fs.FsChannelMembershipDtoStore;
import org.dempsay.agenthub.store.memory.MemoryAgentDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelMembershipDtoStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Channel membership on the core ports: soft revoke with history, role changes, authorization that follows the
 * stored membership on the next call, and persistence across a restart.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 */
class ChannelMembershipTest {
    private static final String ADMIN = UUID.randomUUID().toString();

    @Test
    void addChangeRemoveAndReAddKeepEveryRecordAsHistory() {
        final var memberships = new ChannelMembershipService(new MemoryChannelMembershipDtoStore());
        final var channelId = UUID.randomUUID().toString();
        final var alice = UUID.randomUUID();

        final var added = memberships.setRole(channelId, alice, "member", ADMIN);
        assertTrue(added.succeeded());
        assertTrue(added.value().created());
        assertNull(added.value().previousRole());
        assertTrue(memberships.isActiveMember(channelId, alice.toString()));
        assertFalse(memberships.isActiveMember(UUID.randomUUID().toString(), alice.toString()), "other channel");

        final var same = memberships.setRole(channelId, alice, "member", ADMIN);
        assertFalse(same.value().created());
        assertEquals("member", same.value().previousRole());
        assertEquals(1, memberships.list(channelId, true).response().size(), "no duplicate record");

        final var promoted = memberships.setRole(channelId, alice, "owner", ADMIN);
        assertEquals("member", promoted.value().previousRole());
        assertEquals(added.value().membership().metadata().id(), promoted.value().membership().metadata().id());
        assertTrue(memberships.hasRole(channelId, alice.toString(), "owner"));
        assertEquals("VALIDATION", memberships.setRole(channelId, alice, "boss", ADMIN).code());

        final var removed = memberships.remove(channelId, alice, ADMIN);
        assertTrue(removed.succeeded());
        assertEquals("owner", removed.value().previousRole());
        assertFalse(removed.value().membership().resource().isActive());
        assertEquals(ADMIN, removed.value().membership().resource().revokedByAgentId());
        assertFalse(memberships.isActiveMember(channelId, alice.toString()));
        assertEquals("NOT_FOUND", memberships.remove(channelId, alice, ADMIN).code());

        final var again = memberships.setRole(channelId, alice, "member", ADMIN);
        assertTrue(again.value().created(), "re-adding writes a new record");
        assertNotEquals(added.value().membership().metadata().id(), again.value().membership().metadata().id());
        assertEquals(1, memberships.list(channelId, false).response().size());
        assertEquals(2, memberships.list(channelId, true).response().size(), "the revoked record stays as history");
    }

    @Test
    void privateChannelAccessAndMemberManagementFollowTheStoredMembership() {
        final var agents = new AgentRegistryService(new MemoryAgentDtoStore());
        final var channels = new ChannelService(new MemoryChannelDtoStore());
        final var memberships = new ChannelMembershipService(new MemoryChannelMembershipDtoStore());
        final var authorization = new AuthorizationService(memberships);
        final var access = new ChannelAccessService(channels, agents, authorization);
        final var aliceId = UUID.fromString(agents.create(AgentDto.of("alice", "automated", "online", "active"))
                .response().metadata().id());
        final var bobId = UUID.fromString(agents.create(AgentDto.of("bob", "automated", "online", "active"))
                .response().metadata().id());
        final var channelId = channels.create(channel("vault", "private")).response().metadata().id();
        final var alice = new AuthPrincipal(aliceId, false);

        assertFalse(access.canRead(aliceId, channelId));
        assertFalse(access.canPost(aliceId, channelId));
        assertFalse(access.canBeWoken(aliceId, "vault"));
        assertFalse(authorization.canManageMembers(alice, channelId));

        assertTrue(memberships.setRole(channelId, aliceId, "member", ADMIN).succeeded());
        assertTrue(access.canRead(aliceId, channelId));
        assertTrue(access.canPost(aliceId, channelId));
        assertTrue(access.canBeWoken(aliceId, "vault"));
        assertFalse(access.canRead(bobId, channelId), "another agent gets nothing");
        assertFalse(authorization.canManageMembers(alice, channelId), "a member does not manage members");
        assertTrue(memberships.setRole(channelId, aliceId, "moderator", ADMIN).succeeded());
        assertFalse(authorization.canManageMembers(alice, channelId), "nor does a moderator");

        assertTrue(memberships.setRole(channelId, aliceId, "owner", ADMIN).succeeded());
        assertTrue(authorization.canManageMembers(alice, channelId));
        assertFalse(authorization.canManageMembers(alice, UUID.randomUUID().toString()), "only her own channel");
        assertTrue(authorization.canManageMembers(new AuthPrincipal(bobId, true), channelId));

        assertTrue(memberships.remove(channelId, aliceId, ADMIN).succeeded());
        assertFalse(access.canRead(aliceId, channelId));
        assertFalse(access.canPost(aliceId, channelId));
        assertFalse(access.canBeWoken(aliceId, "vault"));
        assertFalse(authorization.canManageMembers(alice, channelId), "owner-leave leaves only administrators");
    }

    @Test
    void membershipSurvivesARestart(@TempDir final Path root) {
        final var first = new ChannelMembershipService(new FsChannelMembershipDtoStore(root));
        final var channelId = UUID.randomUUID().toString();
        final var alice = UUID.randomUUID();
        final var bob = UUID.randomUUID();
        assertTrue(first.setRole(channelId, alice, "owner", ADMIN).succeeded());
        assertTrue(first.setRole(channelId, bob, "member", ADMIN).succeeded());
        assertTrue(first.remove(channelId, bob, ADMIN).succeeded());
        assertTrue(first.setRole(channelId, bob, "moderator", ADMIN).succeeded());

        final var restarted = new ChannelMembershipService(new FsChannelMembershipDtoStore(root));
        assertTrue(restarted.hasRole(channelId, alice.toString(), "owner"));
        assertTrue(restarted.hasRole(channelId, bob.toString(), "moderator"));
        assertEquals(3, restarted.list(channelId, true).response().size());
        assertEquals(2, restarted.list(channelId, false).response().size());
        assertTrue(restarted.remove(channelId, alice, ADMIN).succeeded());
        assertFalse(new ChannelMembershipService(new FsChannelMembershipDtoStore(root))
                .isActiveMember(channelId, alice.toString()), "a removal survives too");
    }

    private static ChannelDto channel(final String slug, final String visibility) {
        return new ChannelDto(slug, slug, visibility, ADMIN, false, null, null, null, null, null, null, null, null,
                null);
    }
}
