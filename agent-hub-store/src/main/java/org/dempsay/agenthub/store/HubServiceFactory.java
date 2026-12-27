package org.dempsay.agenthub.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import org.dempsay.agenthub.api.model.AgentCredentialDtoStore;
import org.dempsay.agenthub.api.model.ArchiveAuditDtoStore;
import org.dempsay.agenthub.api.model.AgentDtoStore;
import org.dempsay.agenthub.api.model.AuditEntryDtoStore;
import org.dempsay.agenthub.api.model.ChannelDtoStore;
import org.dempsay.agenthub.api.model.ChannelMembershipDtoStore;
import org.dempsay.agenthub.api.model.HubSettingsDtoStore;
import org.dempsay.agenthub.api.model.MessageDtoStore;
import org.dempsay.agenthub.api.model.PushSubscriptionDtoStore;
import org.dempsay.agenthub.api.model.ReadCursorDtoStore;
import org.dempsay.agenthub.core.port.CredentialHashPort;
import org.dempsay.agenthub.core.service.AgentLifecycleService;
import org.dempsay.agenthub.core.service.AgentRegistryService;
import org.dempsay.agenthub.core.service.ArchiveService;
import org.dempsay.agenthub.core.service.IndexedMessageAccess;
import org.dempsay.agenthub.core.service.MemoryMessageVisibilityIndex;
import org.dempsay.agenthub.core.service.AuditService;
import org.dempsay.agenthub.core.service.AuthorizationService;
import org.dempsay.agenthub.core.service.BearerAuthService;
import org.dempsay.agenthub.core.service.BootstrapCredentialService;
import org.dempsay.agenthub.core.service.ChannelAccessService;
import org.dempsay.agenthub.core.service.ChannelMembershipService;
import org.dempsay.agenthub.core.service.ChannelService;
import org.dempsay.agenthub.core.service.CredentialServiceImpl;
import org.dempsay.agenthub.core.service.MessageService;
import org.dempsay.agenthub.core.service.PushSubscriptionService;
import org.dempsay.agenthub.core.service.ReadCursorService;
import org.dempsay.agenthub.core.service.WakeSettingsService;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.store.fs.FsAgentCredentialDtoStore;
import org.dempsay.agenthub.store.fs.FsArchiveAuditDtoStore;
import org.dempsay.agenthub.store.fs.FsAgentDtoStore;
import org.dempsay.agenthub.store.fs.FsAuditEntryDtoStore;
import org.dempsay.agenthub.store.fs.FsChannelDtoStore;
import org.dempsay.agenthub.store.fs.FsChannelMembershipDtoStore;
import org.dempsay.agenthub.store.fs.FsHubSettingsDtoStore;
import org.dempsay.agenthub.store.fs.FsMessageDtoStore;
import org.dempsay.agenthub.store.fs.FsPushSubscriptionDtoStore;
import org.dempsay.agenthub.store.fs.FsReadCursorDtoStore;
import org.dempsay.agenthub.store.hash.Pbkdf2CredentialHasher;
import org.dempsay.agenthub.store.memory.MemoryAgentCredentialDtoStore;
import org.dempsay.agenthub.store.memory.MemoryArchiveAuditDtoStore;
import org.dempsay.agenthub.store.memory.MemoryAgentDtoStore;
import org.dempsay.agenthub.store.memory.MemoryAuditEntryDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelDtoStore;
import org.dempsay.agenthub.store.memory.MemoryChannelMembershipDtoStore;
import org.dempsay.agenthub.store.memory.MemoryHubSettingsDtoStore;
import org.dempsay.agenthub.store.memory.MemoryMessageDtoStore;
import org.dempsay.agenthub.store.memory.MemoryPushSubscriptionDtoStore;
import org.dempsay.agenthub.store.memory.MemoryReadCursorDtoStore;
import org.dempsay.agenthub.store.index.FilesystemMessageVisibilityIndex;

/**
 * Builds the service graph, choosing memory or filesystem stores.
 *
 * <p>The server and the command-line adapter share this factory rather than each
 * wiring stores by hand. A second copy would be free to drift from the first, and a
 * drift there is silent: the board would hash a credential one way on one path and
 * another way on the other.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public final class HubServiceFactory {
    private HubServiceFactory() {
    }

    /**
     * Wires every service against the requested store.
     *
     * @param persistent when true, bind filesystem stores under {@code dataDir};
     *                   when false, bind in-memory stores and ignore {@code dataDir}
     * @param dataDir data directory for the filesystem stores
     * @param pbkdf2Iterations credential hashing cost
     * @param notifications wake-up and live-change sink for the message, agent, credential,
     *                      channel, and membership services
     * @return the wired service graph
     */
    public static HubServiceGraph create(final boolean persistent, final Path dataDir, final int pbkdf2Iterations,
            final NotificationPort notifications) {
        if (persistent) {
            createDirectories(dataDir);
        }

        final AgentDtoStore agentStore = persistent ? new FsAgentDtoStore(dataDir) : new MemoryAgentDtoStore();
        final AgentCredentialDtoStore credentialStore = persistent
                ? new FsAgentCredentialDtoStore(dataDir)
                : new MemoryAgentCredentialDtoStore();
        final ChannelDtoStore channelStore = persistent ? new FsChannelDtoStore(dataDir) : new MemoryChannelDtoStore();
        final ChannelMembershipDtoStore membershipStore = persistent
                ? new FsChannelMembershipDtoStore(dataDir)
                : new MemoryChannelMembershipDtoStore();
        final MessageDtoStore messageStore = persistent ? new FsMessageDtoStore(dataDir) : new MemoryMessageDtoStore();
        final ReadCursorDtoStore readCursorStore = persistent
                ? new FsReadCursorDtoStore(dataDir)
                : new MemoryReadCursorDtoStore();
        final ArchiveAuditDtoStore auditStore = persistent
                ? new FsArchiveAuditDtoStore(dataDir)
                : new MemoryArchiveAuditDtoStore();
        final AuditEntryDtoStore auditEntryStore = persistent
                ? new FsAuditEntryDtoStore(dataDir)
                : new MemoryAuditEntryDtoStore();
        final PushSubscriptionDtoStore pushSubscriptionStore = persistent
                ? new FsPushSubscriptionDtoStore(dataDir)
                : new MemoryPushSubscriptionDtoStore();
        final var index = persistent
                ? new FilesystemMessageVisibilityIndex(dataDir)
                : new MemoryMessageVisibilityIndex();
        final var messagesAccess = new IndexedMessageAccess(messageStore, index);
        if (messagesAccess.reconcileIfNeeded().wasError()) {
            throw new IllegalStateException("Unable to build the message visibility index");
        }

        final CredentialHashPort hasher = new Pbkdf2CredentialHasher(pbkdf2Iterations);
        final var agents = new AgentRegistryService(agentStore, notifications);
        final var credentials = new CredentialServiceImpl(credentialStore, hasher, notifications);
        final var channels = new ChannelService(channelStore, notifications);
        final var memberships = new ChannelMembershipService(membershipStore, notifications);
        final var authorization = new AuthorizationService(memberships);
        final HubSettingsDtoStore settingsStore = persistent
                ? new FsHubSettingsDtoStore(dataDir)
                : new MemoryHubSettingsDtoStore();

        return new HubServiceGraph(
                agents,
                credentials,
                channels,
                new MessageService(messagesAccess, notifications),
                new BearerAuthService(credentialStore, agentStore, hasher),
                authorization,
                notifications,
                new BootstrapCredentialService(agents, credentials),
                new WakeSettingsService(agents, settingsStore, channels),
                new ReadCursorService(readCursorStore, messagesAccess, channels, authorization),
                new ArchiveService(messagesAccess, channels, agents, auditStore, authorization, Clock.systemUTC()),
                new AuditService(auditEntryStore),
                new ChannelAccessService(channels, agents, authorization),
                new AgentLifecycleService(agents, credentials),
                memberships,
                new PushSubscriptionService(pushSubscriptionStore));
    }

    private static void createDirectories(final Path dataDir) {
        try {
            Files.createDirectories(dataDir);
        } catch (final IOException e) {
            throw new UncheckedIOException("Unable to create data directory " + dataDir, e);
        }
    }
}