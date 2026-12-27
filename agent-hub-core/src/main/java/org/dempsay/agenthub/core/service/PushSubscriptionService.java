package org.dempsay.agenthub.core.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.dempsay.aether.api.access.AetherPrincipal;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.UpdateOptions;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;
import org.dempsay.agenthub.api.model.PushSubscriptionDtoStore;
import org.dempsay.agenthub.core.PushRules;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.core.port.PushPreferences;
import org.dempsay.agenthub.core.port.PushPreferencesUpdate;
import org.dempsay.agenthub.core.port.PushSubscriptionChange;
import org.dempsay.agenthub.core.port.PushSubscriptionPort;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Aether-backed {@link PushSubscriptionPort}.
 *
 * <p>Writes run under one lock so concurrent registrations for the same endpoint never
 * create duplicate records. Each agent is capped at {@value #MAX_SUBSCRIPTIONS_PER_AGENT} active
 * subscriptions by default; when a brand-new endpoint is registered at capacity, the oldest
 * subscription(s) for that agent are evicted so fresh browser installs and re-subscriptions are
 * never blocked behind stale endpoints awaiting 404/410 cleanup.
 *
 * @since 1.1.0
 */
public final class PushSubscriptionService implements PushSubscriptionPort {
    /** Default maximum number of active push subscriptions retained per agent. */
    public static final int MAX_SUBSCRIPTIONS_PER_AGENT = 10;

    private static final String VALIDATION = "VALIDATION";
    private static final String NOT_FOUND = "NOT_FOUND";
    private static final String INTERNAL = "INTERNAL";

    private static final Comparator<AetherPersisted<PushSubscriptionDto>> OLDEST_FIRST = Comparator
            .comparing((AetherPersisted<PushSubscriptionDto> row) -> row.metadata().createdAt())
            .thenComparing(row -> row.metadata().id());

    private final PushSubscriptionDtoStore store;
    private final int maxSubscriptionsPerAgent;
    private final Object lock = new Object();

    /**
     * Creates the push subscription service with the default per-agent cap
     * ({@value #MAX_SUBSCRIPTIONS_PER_AGENT}).
     *
     * @param store Aether subscription store
     */
    public PushSubscriptionService(final PushSubscriptionDtoStore store) {
        this(store, MAX_SUBSCRIPTIONS_PER_AGENT);
    }

    /**
     * Creates the push subscription service with an explicit per-agent subscription cap.
     *
     * @param store Aether subscription store
     * @param maxSubscriptionsPerAgent positive maximum subscriptions retained per agent
     */
    public PushSubscriptionService(final PushSubscriptionDtoStore store, final int maxSubscriptionsPerAgent) {
        if (maxSubscriptionsPerAgent < 1) {
            throw new IllegalArgumentException("maxSubscriptionsPerAgent must be positive");
        }
        this.store = store;
        this.maxSubscriptionsPerAgent = maxSubscriptionsPerAgent;
    }

    @Override
    public Outcome<PushSubscriptionChange> upsert(
            final UUID agentId,
            final String endpoint,
            final String p256dh,
            final String auth,
            final PushPreferencesUpdate preferences) {
        if (Objects.isNull(agentId)) {
            return Outcome.fail(VALIDATION, "agentId is required");
        }
        final var endpointProblem = PushRules.endpointProblem(endpoint);
        if (endpointProblem != null) {
            return Outcome.fail(VALIDATION, endpointProblem);
        }
        final var p256dhProblem = PushRules.p256dhProblem(p256dh);
        if (p256dhProblem != null) {
            return Outcome.fail(VALIDATION, p256dhProblem);
        }
        final var authProblem = PushRules.authProblem(auth);
        if (authProblem != null) {
            return Outcome.fail(VALIDATION, authProblem);
        }

        final var normalizedEndpoint = endpoint.trim();
        final var normalizedP256dh = PushRules.normalizeBase64Url(p256dh);
        final var normalizedAuth = PushRules.normalizeBase64Url(auth);
        final var agentIdStr = agentId.toString();

        synchronized (lock) {
            final var listed = store.list(e -> { }, AetherPrincipal.system());
            if (listed.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to read push subscriptions");
            }
            AetherPersisted<PushSubscriptionDto> existingForAgent = null;
            final var otherForAgent = new ArrayList<AetherPersisted<PushSubscriptionDto>>();
            final var staleForOthers = new ArrayList<AetherPersisted<PushSubscriptionDto>>();
            for (final var row : listed.response()) {
                if (normalizedEndpoint.equals(row.resource().endpoint())) {
                    if (agentIdStr.equals(row.resource().agentId())) {
                        existingForAgent = row;
                    } else {
                        staleForOthers.add(row);
                    }
                } else if (agentIdStr.equals(row.resource().agentId())) {
                    otherForAgent.add(row);
                }
            }
            // A browser push endpoint belongs to one browser profile: if a different agent
            // signs in on the same device and subscribes, remove the prior owner's record so
            // it never receives pushes on the new agent's browser.
            for (final var stale : staleForOthers) {
                store.delete(e -> { }, AetherPrincipal.system(), stale.metadata().id());
            }

            if (existingForAgent != null) {
                final var currentPrefs = PushPreferences.from(existingForAgent.resource());
                final var nextPrefs = preferences != null && preferences.hasAny()
                        ? preferences.applyTo(currentPrefs)
                        : currentPrefs;
                final var updatedDto = existingForAgent.resource()
                        .withKeys(normalizedP256dh, normalizedAuth)
                        .withPreferences(
                                nextPrefs.mentions(),
                                nextPrefs.replies(),
                                nextPrefs.directMessages(),
                                nextPrefs.channelActivity());
                final var updated = store.update(e -> { }, AetherPrincipal.system(),
                        existingForAgent.metadata().id(), updatedDto,
                        existingForAgent.metadata().version(), UpdateOptions.defaults());
                if (updated.wasError()) {
                    return Outcome.fail(INTERNAL, "Failed to update push subscription");
                }
                return Outcome.ok(new PushSubscriptionChange(updated.response(), false));
            }

            // Enforce per-agent subscription cap by evicting the oldest subscription(s) first so
            // fresh device registrations are never blocked behind stale browser endpoints.
            if (otherForAgent.size() >= maxSubscriptionsPerAgent) {
                otherForAgent.sort(OLDEST_FIRST);
                final int evictCount = otherForAgent.size() - maxSubscriptionsPerAgent + 1;
                for (int i = 0; i < evictCount; i++) {
                    final var evicted = store.delete(e -> { }, AetherPrincipal.system(),
                            otherForAgent.get(i).metadata().id());
                    if (evicted.wasError()) {
                        return Outcome.fail(INTERNAL, "Failed to evict oldest push subscription");
                    }
                }
            }

            final var initialPrefs = preferences != null && preferences.hasAny()
                    ? preferences.applyTo(PushPreferences.DEFAULTS)
                    : PushPreferences.DEFAULTS;
            final var createdDto = PushSubscriptionDto
                    .withDefaults(agentIdStr, normalizedEndpoint, normalizedP256dh, normalizedAuth)
                    .withPreferences(
                            initialPrefs.mentions(),
                            initialPrefs.replies(),
                            initialPrefs.directMessages(),
                            initialPrefs.channelActivity());
            final var created = store.create(e -> { }, AetherPrincipal.system(), createdDto);
            if (created.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to save push subscription");
            }
            return Outcome.ok(new PushSubscriptionChange(created.response(), true));
        }
    }

    @Override
    public Outcome<Boolean> deleteByEndpoint(final UUID agentId, final String endpoint) {
        if (Objects.isNull(agentId)) {
            return Outcome.fail(VALIDATION, "agentId is required");
        }
        final var endpointProblem = PushRules.endpointProblem(endpoint);
        if (endpointProblem != null) {
            return Outcome.fail(VALIDATION, endpointProblem);
        }
        final var normalizedEndpoint = endpoint.trim();
        final var agentIdStr = agentId.toString();

        synchronized (lock) {
            final var listed = store.list(e -> { }, AetherPrincipal.system());
            if (listed.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to read push subscriptions");
            }
            final var matches = listed.response().stream()
                    .filter(row -> agentIdStr.equals(row.resource().agentId())
                            && normalizedEndpoint.equals(row.resource().endpoint()))
                    .toList();
            if (matches.isEmpty()) {
                return Outcome.fail(NOT_FOUND, "Push subscription not found");
            }
            for (final var match : matches) {
                final var deleted = store.delete(e -> { }, AetherPrincipal.system(), match.metadata().id());
                if (deleted.wasError()) {
                    return Outcome.fail(INTERNAL, "Failed to delete push subscription");
                }
            }
            return Outcome.ok(Boolean.TRUE);
        }
    }

    @Override
    public Outcome<Boolean> deleteById(final String subscriptionId) {
        if (Objects.isNull(subscriptionId) || subscriptionId.isBlank()) {
            return Outcome.fail(VALIDATION, "subscriptionId is required");
        }
        synchronized (lock) {
            final var existing = store.read(e -> { }, AetherPrincipal.system(), subscriptionId);
            if (existing.wasError()) {
                return Outcome.fail(NOT_FOUND, "Push subscription not found");
            }
            final var deleted = store.delete(e -> { }, AetherPrincipal.system(), subscriptionId);
            if (deleted.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to delete push subscription");
            }
            return Outcome.ok(Boolean.TRUE);
        }
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<PushSubscriptionDto>>> listForAgent(final UUID agentId) {
        if (Objects.isNull(agentId)) {
            return ExceptionalResponse.success(List.of());
        }
        final var listed = store.list(e -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var agentIdStr = agentId.toString();
        return ExceptionalResponse.success(listed.response().stream()
                .filter(row -> agentIdStr.equals(row.resource().agentId()))
                .sorted(OLDEST_FIRST)
                .toList());
    }

    @Override
    public ExceptionalResponse<List<AetherPersisted<PushSubscriptionDto>>> listAll() {
        final var listed = store.list(e -> { }, AetherPrincipal.system());
        if (listed.wasError()) {
            return ExceptionalResponse.failure();
        }
        return ExceptionalResponse.success(listed.response().stream()
                .sorted(OLDEST_FIRST)
                .toList());
    }

    @Override
    public Outcome<List<AetherPersisted<PushSubscriptionDto>>> updatePreferences(
            final UUID agentId,
            final String endpoint,
            final PushPreferencesUpdate preferences) {
        if (Objects.isNull(agentId)) {
            return Outcome.fail(VALIDATION, "agentId is required");
        }
        if (Objects.isNull(preferences) || !preferences.hasAny()) {
            return Outcome.fail(VALIDATION, "Provide at least one preference field");
        }
        String normalizedEndpoint = null;
        if (Objects.nonNull(endpoint) && !endpoint.isBlank()) {
            final var endpointProblem = PushRules.endpointProblem(endpoint);
            if (endpointProblem != null) {
                return Outcome.fail(VALIDATION, endpointProblem);
            }
            normalizedEndpoint = endpoint.trim();
        }
        final var agentIdStr = agentId.toString();
        final var targetEndpoint = normalizedEndpoint;

        synchronized (lock) {
            final var listed = store.list(e -> { }, AetherPrincipal.system());
            if (listed.wasError()) {
                return Outcome.fail(INTERNAL, "Failed to read push subscriptions");
            }
            final var targets = listed.response().stream()
                    .filter(row -> agentIdStr.equals(row.resource().agentId()))
                    .filter(row -> targetEndpoint == null || targetEndpoint.equals(row.resource().endpoint()))
                    .sorted(OLDEST_FIRST)
                    .toList();
            if (targets.isEmpty()) {
                return Outcome.fail(NOT_FOUND, "No matching push subscription found");
            }
            final var updatedList = new ArrayList<AetherPersisted<PushSubscriptionDto>>(targets.size());
            for (final var target : targets) {
                final var merged = preferences.applyTo(PushPreferences.from(target.resource()));
                final var nextDto = target.resource().withPreferences(
                        merged.mentions(),
                        merged.replies(),
                        merged.directMessages(),
                        merged.channelActivity());
                final var updated = store.update(e -> { }, AetherPrincipal.system(),
                        target.metadata().id(), nextDto,
                        target.metadata().version(), UpdateOptions.defaults());
                if (updated.wasError()) {
                    return Outcome.fail(INTERNAL, "Failed to update push preferences");
                }
                updatedList.add(updated.response());
            }
            return Outcome.ok(List.copyOf(updatedList));
        }
    }
}
