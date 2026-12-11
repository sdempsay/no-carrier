package org.dempsay.agenthub.core.service;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.ChannelDtoStore;
import org.dempsay.agenthub.core.IdList;
import org.dempsay.agenthub.core.port.ChannelChange;
import org.dempsay.agenthub.core.port.ChannelPort;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Default channel service using Aether stores.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public class ChannelService implements ChannelPort {
    private static final String NOT_FOUND = "NOT_FOUND";
    private static final String CONFLICT = "CONFLICT";
    private static final String INTERNAL = "INTERNAL";
    private static final String VALIDATION = "VALIDATION";
    private static final Pattern SLUG = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final int MAX_SLUG_LENGTH = 64;
    private static final int MAX_NAME_LENGTH = 100;

    private final ChannelDtoStore store;
    private final NotificationPort notifications;
    private final Object slugLock = new Object();

    public ChannelService(final ChannelDtoStore store) {
        this(store, new NoOpNotificationPort());
    }

    /**
     * Creates the service with a channel-change notification sink.
     *
     * @param store channel store
     * @param notifications sink notified after a successful create or update; null means none
     */
    public ChannelService(final ChannelDtoStore store, final NotificationPort notifications) {
        this.store = store;
        this.notifications = notifications == null ? new NoOpNotificationPort() : notifications;
    }

    @Override
    public ExceptionalResponse<AetherPersisted<ChannelDto>> create(final ChannelDto dto) {
        synchronized (slugLock) {
            final var existing = store.list((final var e) -> { }, AetherPrincipal.system());
            if (existing.wasError()
                    || existing.response().stream().anyMatch((final var c) -> c.resource().answersTo(dto.slug()))) {
                return ExceptionalResponse.failure();
            }
            final var response = store.create(e -> { }, AetherPrincipal.system(), dto);
            if (response.wasNoError()) {
                notifications.notifyChannelChanged(new ChannelChange(response.response().metadata().id(), null, false));
                return ExceptionalResponse.success(response.response());
            } else {
                return ExceptionalResponse.failure();
            }
        }
    }

    @Override
    public ExceptionalResponse<AetherPersisted<ChannelDto>> get(final UUID channelId) {
        final var response = store.read(e -> { }, AetherPrincipal.system(), channelId.toString());
        if (response.wasNoError()) {
            return ExceptionalResponse.success(response.response());
        } else {
            return ExceptionalResponse.failure();
        }
    }

    @Override
    public ExceptionalResponse<AetherPersisted<ChannelDto>> getBySlug(final String slug) {
        final var response = store.list(e -> { }, AetherPrincipal.system());
        if (response.wasNoError()) {
            return response.response().stream()
                .filter((final var c) -> c.resource().answersTo(slug))
                .filter(c -> !Boolean.TRUE.equals(c.resource().deleted()))
                .findFirst()
                .map(ExceptionalResponse::success)
                .orElse(ExceptionalResponse.failure());
        } else {
            return ExceptionalResponse.failure();
        }
    }

    @Override
    public ExceptionalResponse<AetherPersisted<ChannelDto>> getBySlugAny(final String slug) {
        final var response = store.list((final var e) -> { }, AetherPrincipal.system());
        if (response.wasError()) {
            return ExceptionalResponse.failure();
        }
        return response.response().stream()
                .filter((final var c) -> c.resource().answersTo(slug))
                .findFirst()
                .map(ExceptionalResponse::success)
                .orElse(ExceptionalResponse.failure());
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<ChannelDto>>> listPublic() {
        final var response = store.list(e -> { }, AetherPrincipal.system());
        if (response.wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(response.response().stream()
            .filter(c -> "public".equals(c.resource().visibility()))
            .filter(c -> !c.resource().isDeleted() && !c.resource().isArchived())
            .collect(Collectors.toList()));
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<ChannelDto>>> listActive() {
        final var response = store.list(e -> { }, AetherPrincipal.system());
        if (response.wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(response.response().stream()
            .filter(c -> !c.resource().isDeleted() && !c.resource().isArchived())
            .collect(Collectors.toList()));
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<ChannelDto>>> listArchived() {
        final var response = store.list((final var e) -> { }, AetherPrincipal.system());
        if (response.wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(response.response().stream()
            .filter((final var c) -> !c.resource().isDeleted() && c.resource().isArchived())
            .collect(Collectors.toList()));
    }

    @Override
    public ExceptionalResponse<AetherPersisted<ChannelDto>> updateName(final UUID channelId, final String name) {
        final var response = store.read(e -> { }, AetherPrincipal.system(), channelId.toString());
        if (!response.wasNoError()) {
            return ExceptionalResponse.failure();
        }

        var channel = response.response().resource();
        var updated = new ChannelDto(
                channel.slug(),
                name,
                channel.visibility(),
                channel.createdByAgentId(),
                channel.deleted(),
                channel.deletedAt(),
                channel.deletedByAgentId(),
                channel.restoredAt(),
                channel.restoredByAgentId(),
                channel.agentInstructions(),
                channel.archived(),
                channel.archivedAt(),
                channel.archivedByAgentId(),
                channel.previousSlugs());

        final var updateResponse = store.update(e -> { }, AetherPrincipal.system(), channelId.toString(),
                updated, response.response().metadata().version(), UpdateOptions.defaults());
        if (updateResponse.wasNoError()) {
            notifications.notifyChannelChanged(new ChannelChange(channelId.toString(), null, false));
            return ExceptionalResponse.success(updateResponse.response());
        } else {
            return ExceptionalResponse.failure();
        }
    }


    @Override
    public ExceptionalResponse<AetherPersisted<ChannelDto>> updateAgentInstructions(final UUID channelId,
            final String agentInstructions) {
        final var response = store.read(e -> { }, AetherPrincipal.system(), channelId.toString());
        if (!response.wasNoError()) {
            return ExceptionalResponse.failure();
        }
        final var channel = response.response().resource();
        final var updated = new ChannelDto(
                channel.slug(),
                channel.name(),
                channel.visibility(),
                channel.createdByAgentId(),
                channel.deleted(),
                channel.deletedAt(),
                channel.deletedByAgentId(),
                channel.restoredAt(),
                channel.restoredByAgentId(),
                agentInstructions,
                channel.archived(),
                channel.archivedAt(),
                channel.archivedByAgentId(),
                channel.previousSlugs());
        final var updateResponse = store.update(e -> { }, AetherPrincipal.system(), channelId.toString(),
                updated, response.response().metadata().version(), UpdateOptions.defaults());
        if (updateResponse.wasNoError()) {
            notifications.notifyChannelChanged(new ChannelChange(channelId.toString(), null, false));
            return ExceptionalResponse.success(updateResponse.response());
        }
        return ExceptionalResponse.failure();
    }

    @Override
    public ExceptionalResponse<AetherPersisted<ChannelDto>> delete(final UUID channelId, final String deletedByAgentId, final String deletedAt) {
        final var response = store.read(e -> { }, AetherPrincipal.system(), channelId.toString());
        if (!response.wasNoError()) {
            return ExceptionalResponse.failure();
        }

        var channel = response.response().resource();
        var updated = new ChannelDto(
                channel.slug(),
                channel.name(),
                channel.visibility(),
                channel.createdByAgentId(),
                true,
                deletedAt,
                deletedByAgentId,
                null,
                null,
                channel.agentInstructions(),
                channel.archived(),
                channel.archivedAt(),
                channel.archivedByAgentId(),
                channel.previousSlugs());

        final var updateResponse = store.update(e -> { }, AetherPrincipal.system(), channelId.toString(),
                updated, response.response().metadata().version(), UpdateOptions.defaults());
        if (updateResponse.wasNoError()) {
            notifications.notifyChannelChanged(new ChannelChange(channelId.toString(), null, false));
            return ExceptionalResponse.success(updateResponse.response());
        } else {
            return ExceptionalResponse.failure();
        }
    }

    @Override
    public Outcome<AetherPersisted<ChannelDto>> archive(final UUID channelId, final String archivedByAgentId,
            final String archivedAt) {
        return transition(channelId, (final ChannelDto channel) -> {
            if (channel.isDeleted()) {
                return "The channel is deleted";
            }
            return channel.isArchived() ? "The channel is already archived" : null;
        }, (final ChannelDto channel) -> channel.archive(archivedAt, archivedByAgentId));
    }

    @Override
    public Outcome<AetherPersisted<ChannelDto>> unarchive(final UUID channelId) {
        return transition(channelId, (final ChannelDto channel) -> {
            if (channel.isDeleted()) {
                return "The channel is deleted";
            }
            return channel.isArchived() ? null : "The channel is not archived";
        }, ChannelDto::unarchive);
    }

    @Override
    public Outcome<AetherPersisted<ChannelDto>> updateVisibility(final UUID channelId, final String visibility) {
        return transition(channelId, (final ChannelDto channel) ->
                visibility.equals(channel.visibility()) ? "The channel is already " + visibility : null,
                (final ChannelDto channel) -> channel.withVisibility(visibility));
    }

    @Override
    public Outcome<AetherPersisted<ChannelDto>> rename(final UUID channelId, final String newSlug,
            final String requestedName) {
        final var newName = Objects.isNull(requestedName) ? null : requestedName.trim();
        if (Objects.isNull(newSlug) || newSlug.length() > MAX_SLUG_LENGTH || !SLUG.matcher(newSlug).matches()) {
            return Outcome.fail(VALIDATION, "slug must be lowercase letters and digits separated by single hyphens,"
                    + " at most " + MAX_SLUG_LENGTH + " characters");
        }
        if (Objects.nonNull(newName) && (newName.isBlank() || newName.length() > MAX_NAME_LENGTH)) {
            return Outcome.fail(VALIDATION, "name must be 1 to " + MAX_NAME_LENGTH + " characters");
        }
        synchronized (slugLock) {
            final var listed = store.list((final var e) -> { }, AetherPrincipal.system());
            if (listed.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to read the channels");
            }
            final var current = listed.response().stream()
                    .filter((final var c) -> channelId.toString().equals(c.metadata().id()))
                    .findFirst();
            if (current.isEmpty()) {
                return Outcome.fail(NOT_FOUND, "Channel not found");
            }
            final var channel = current.get().resource();
            if (newSlug.equals(channel.slug())) {
                return Outcome.fail(CONFLICT, "The channel already has that slug");
            }
            if (listed.response().stream().anyMatch((final var c) -> c.resource().answersTo(newSlug))) {
                return Outcome.fail(CONFLICT, "That slug is taken or reserved by a channel's old slug");
            }
            final var renamed = channel.rename(newSlug, newName);
            if (Objects.nonNull(renamed.previousSlugs()) && renamed.previousSlugs().length() > IdList.MAX_CHARS) {
                return Outcome.fail(CONFLICT, "The channel has no room left to reserve another old slug");
            }
            final var updated = store.update((final var e) -> { }, AetherPrincipal.system(), channelId.toString(),
                    renamed, current.get().metadata().version(), UpdateOptions.defaults());
            if (updated.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to rename the channel");
            }
            notifications.notifyChannelChanged(new ChannelChange(channelId.toString(), null, false));
            return Outcome.ok(updated.response());
        }
    }

    @Override
    public Outcome<AetherPersisted<ChannelDto>> restore(final UUID channelId, final String restoredByAgentId,
            final String restoredAt) {
        return transition(channelId, (final ChannelDto channel) ->
                channel.isDeleted() ? null : "The channel is not deleted",
                (final ChannelDto channel) -> channel.restore(restoredAt, restoredByAgentId));
    }

    private Outcome<AetherPersisted<ChannelDto>> transition(final UUID channelId,
            final Function<ChannelDto, String> conflict, final UnaryOperator<ChannelDto> change) {
        final var response = store.read(e -> { }, AetherPrincipal.system(), channelId.toString());
        if (response.wasError()) {
            return Outcome.fail(NOT_FOUND, "Channel not found");
        }
        final var problem = conflict.apply(response.response().resource());
        if (Objects.nonNull(problem)) {
            return Outcome.fail(CONFLICT, problem);
        }
        final var wasPublic = "public".equals(response.response().resource().visibility());
        final var updated = store.update(e -> { }, AetherPrincipal.system(), channelId.toString(),
                change.apply(response.response().resource()), response.response().metadata().version(),
                UpdateOptions.defaults());
        if (updated.wasError()) {
            return Outcome.fail(INTERNAL, "Failed to update the channel");
        }
        notifications.notifyChannelChanged(new ChannelChange(channelId.toString(), null, wasPublic));
        return Outcome.ok(updated.response());
    }
}
