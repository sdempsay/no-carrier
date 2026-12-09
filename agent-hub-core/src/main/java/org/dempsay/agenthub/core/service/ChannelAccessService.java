package org.dempsay.agenthub.core.service;

import java.util.Objects;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.port.AgentRegistryPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.AuthorizationPort;
import org.dempsay.agenthub.core.port.ChannelAccessPort;
import org.dempsay.agenthub.core.port.ChannelPort;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Default {@link ChannelAccessPort}: reloads the agent and the channel on every call.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class ChannelAccessService implements ChannelAccessPort {
    private static final String PUBLIC_VISIBILITY = "public";

    private final ChannelPort channels;
    private final AgentRegistryPort agents;
    private final AuthorizationPort authorization;

    /**
     * Creates the access service.
     *
     * @param channels channel port
     * @param agents agent registry
     * @param authorization authorization port
     */
    public ChannelAccessService(final ChannelPort channels, final AgentRegistryPort agents,
            final AuthorizationPort authorization) {
        this.channels = channels;
        this.agents = agents;
        this.authorization = authorization;
    }

    @Override
    public boolean canRead(final UUID agentId, final String channelId) {
        final var channel = load(channelId);
        return channel.wasNoError() && allowed(agentId, channel.response(), false);
    }

    @Override
    public boolean canPost(final UUID agentId, final String channelId) {
        final var channel = load(channelId);
        return channel.wasNoError() && !channel.response().resource().isDeleted()
                && !channel.response().resource().isArchived() && allowed(agentId, channel.response(), true);
    }

    @Override
    public boolean canBeWoken(final UUID agentId, final String channelSlug) {
        if (Objects.isNull(channelSlug) || channelSlug.isBlank()) {
            return false;
        }
        final var channel = channels.getBySlug(channelSlug);
        return channel.wasNoError() && !channel.response().resource().isArchived()
                && allowed(agentId, channel.response(), false);
    }

    private ExceptionalResponse<AetherPersisted<ChannelDto>> load(
            final String channelId) {
        final var parsed = ExceptionalSupplier.of(() -> UUID.fromString(channelId)).execute();
        if (parsed.wasError()) {
            return ExceptionalResponse.failure();
        }
        return channels.get(parsed.response());
    }

    private boolean allowed(final UUID agentId, final AetherPersisted<ChannelDto> channel, final boolean write) {
        if (Objects.isNull(agentId)) {
            return false;
        }
        final var agent = agents.get(agentId);
        if (agent.wasError() || !"active".equals(agent.response().resource().lifecycleState())) {
            return false;
        }
        final var principal = new AuthPrincipal(agentId,
                BootstrapCredentialService.ADMIN_NAME.equalsIgnoreCase(agent.response().resource().name()));
        final var isPublic = PUBLIC_VISIBILITY.equals(channel.resource().visibility());
        return write
                ? authorization.canPostToChannel(principal, channel.metadata().id(), isPublic)
                : authorization.canAccessChannel(principal, channel.metadata().id(), isPublic);
    }
}
