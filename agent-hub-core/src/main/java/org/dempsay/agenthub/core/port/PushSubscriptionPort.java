package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Persistence and preference management for Web Push subscriptions.
 *
 * @since 1.1.0
 */
public interface PushSubscriptionPort {

    /**
     * Creates or updates a push subscription keyed by {@code endpoint} for the given agent.
     *
     * <p>When the same agent re-subscribes the same endpoint, encryption keys are updated and
     * existing preferences are preserved unless {@code preferences} supplies explicit changes.
     * Implementations bound the number of stored subscriptions per agent (evicting the oldest
     * subscription when a new endpoint is registered at capacity).
     *
     * @param agentId owning agent id
     * @param endpoint HTTPS push endpoint URL
     * @param p256dh base64url-encoded 65-byte uncompressed P-256 public key
     * @param auth base64url-encoded 16-byte authentication secret
     * @param preferences optional preference overrides, or null
     * @return stored subscription and whether it was newly created
     */
    Outcome<PushSubscriptionChange> upsert(
            UUID agentId,
            String endpoint,
            String p256dh,
            String auth,
            PushPreferencesUpdate preferences);

    /**
     * Deletes a subscription belonging to {@code agentId} matching {@code endpoint}.
     *
     * @param agentId owning agent id
     * @param endpoint HTTPS push endpoint URL
     * @return true when deleted, or NOT_FOUND when absent
     */
    Outcome<Boolean> deleteByEndpoint(UUID agentId, String endpoint);

    /**
     * Deletes a subscription by store record id (for example after a 404 or 410 from a push service).
     *
     * @param subscriptionId stored record id
     * @return true when deleted, or NOT_FOUND when absent
     */
    Outcome<Boolean> deleteById(String subscriptionId);

    /**
     * Lists all subscriptions belonging to {@code agentId}.
     *
     * @param agentId owning agent id
     * @return subscriptions for that agent
     */
    ExceptionalResponse<List<AetherPersisted<PushSubscriptionDto>>> listForAgent(UUID agentId);

    /**
     * Lists all stored push subscriptions across all agents.
     *
     * @return all subscriptions
     */
    ExceptionalResponse<List<AetherPersisted<PushSubscriptionDto>>> listAll();

    /**
     * Updates preferences for one subscription (when {@code endpoint} is non-null) or all
     * subscriptions belonging to {@code agentId} (when {@code endpoint} is null).
     *
     * @param agentId owning agent id
     * @param endpoint optional endpoint selector, or null to update all of the agent's subscriptions
     * @param preferences preference updates to apply
     * @return the updated subscriptions, or NOT_FOUND if the agent has no matching subscription
     */
    Outcome<List<AetherPersisted<PushSubscriptionDto>>> updatePreferences(
            UUID agentId,
            String endpoint,
            PushPreferencesUpdate preferences);
}
