package org.dempsay.agenthub.core.service;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.ChannelMembershipDto;
import org.dempsay.agenthub.api.model.ChannelMembershipDtoStore;
import org.dempsay.agenthub.core.port.ChannelChange;
import org.dempsay.agenthub.core.port.ChannelMembershipPort;
import org.dempsay.agenthub.core.port.MembershipChange;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Aether-backed {@link ChannelMembershipPort}.
 *
 * <p>Writes run under one lock so an agent never holds two active memberships of one channel.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class ChannelMembershipService implements ChannelMembershipPort {
    private static final String VALIDATION = "VALIDATION";
    private static final String NOT_FOUND = "NOT_FOUND";
    private static final String INTERNAL = "INTERNAL";
    private static final Set<String> ROLES = Set.of(OWNER, MODERATOR, MEMBER);
    private static final Comparator<AetherPersisted<ChannelMembershipDto>> OLDEST_FIRST = Comparator
            .comparing((AetherPersisted<ChannelMembershipDto> row) -> row.metadata().createdAt())
            .thenComparing((final var row) -> row.metadata().id());

    private final ChannelMembershipDtoStore store;
    private final NotificationPort notifications;
    private final Object lock = new Object();

    /**
     * Creates the service.
     *
     * @param store membership store
     */
    public ChannelMembershipService(final ChannelMembershipDtoStore store) {
        this(store, new NoOpNotificationPort());
    }

    /**
     * Creates the service with a channel-change notification sink.
     *
     * @param store membership store
     * @param notifications sink notified after a successful grant, role change, or revoke,
     *                      narrowed to the affected agent; null means no notifications
     */
    public ChannelMembershipService(final ChannelMembershipDtoStore store, final NotificationPort notifications) {
        this.store = store;
        this.notifications = notifications == null ? new NoOpNotificationPort() : notifications;
    }

    @Override
    public boolean isActiveMember(final String channelId, final String agentId) {
        final var found = active(channelId, agentId);
        return found.wasNoError() && found.response().isPresent();
    }

    @Override
    public boolean hasRole(final String channelId, final String agentId, final String role) {
        final var found = active(channelId, agentId);
        return found.wasNoError() && found.response().isPresent()
                && Objects.equals(role, found.response().get().resource().role());
    }

    @Override
    public Outcome<MembershipChange> setRole(final String channelId, final UUID agentId, final String role,
            final String actorAgentId) {
        if (Objects.isNull(role) || !ROLES.contains(role)) {
            return Outcome.fail(VALIDATION, "role must be one of owner, moderator, member");
        }
        synchronized (lock) {
            final var found = active(channelId, agentId.toString());
            if (found.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to read the channel members");
            }
            if (found.response().isEmpty()) {
                final var created = store.create((final var e) -> { }, AetherPrincipal.system(),
                        new ChannelMembershipDto(channelId, agentId.toString(), role, actorAgentId, null, null));
                if (created.wasError()) {
                    return Outcome.fail(INTERNAL, "Failed to add the member");
                }
                notifications.notifyChannelChanged(new ChannelChange(channelId, agentId.toString(), false));
                return Outcome.ok(new MembershipChange(created.response(), null, true));
            }
            final var current = found.response().get();
            final var previous = current.resource().role();
            if (previous.equals(role)) {
                return Outcome.ok(new MembershipChange(current, previous, false));
            }
            final var updated = store.update((final var e) -> { }, AetherPrincipal.system(), current.metadata().id(),
                    current.resource().withRole(role), current.metadata().version(), UpdateOptions.defaults());
            if (updated.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to change the member's role");
            }
            notifications.notifyChannelChanged(new ChannelChange(channelId, agentId.toString(), false));
            return Outcome.ok(new MembershipChange(updated.response(), previous, false));
        }
    }

    @Override
    public Outcome<MembershipChange> remove(final String channelId, final UUID agentId, final String actorAgentId) {
        synchronized (lock) {
            final var found = active(channelId, agentId.toString());
            if (found.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to read the channel members");
            }
            if (found.response().isEmpty()) {
                return Outcome.fail(NOT_FOUND, "The agent is not an active member of the channel");
            }
            final var current = found.response().get();
            final var updated = store.update((final var e) -> { }, AetherPrincipal.system(), current.metadata().id(),
                    current.resource().revoke(Instant.now().toString(), actorAgentId), current.metadata().version(),
                    UpdateOptions.defaults());
            if (updated.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to remove the member");
            }
            notifications.notifyChannelChanged(new ChannelChange(channelId, agentId.toString(), false));
            return Outcome.ok(new MembershipChange(updated.response(), current.resource().role(), false));
        }
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<ChannelMembershipDto>>> list(final String channelId,
            final boolean includeRevoked) {
        final var listed = store.list((final var e) -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(listed.response().stream()
                .filter((final var row) -> channelId.equals(row.resource().channelId()))
                .filter((final var row) -> includeRevoked || row.resource().isActive())
                .sorted(OLDEST_FIRST)
                .toList());
    }

    private ExceptionalResponse<Optional<AetherPersisted<ChannelMembershipDto>>> active(
            final String channelId, final String agentId) {
        final var listed = store.list((final var e) -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(listed.response().stream()
                .filter((final var row) -> row.resource().isActive())
                .filter((final var row) -> channelId.equals(row.resource().channelId())
                        && agentId.equals(row.resource().agentId()))
                .findFirst());
    }
}
