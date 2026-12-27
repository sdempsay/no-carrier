package org.dempsay.agenthub.core.port;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;

/**
 * Result of creating or updating a push subscription.
 *
 * @param subscription stored subscription record
 * @param created true when a new subscription was created, false when an existing one was updated
 * @since 1.1.0
 */
public record PushSubscriptionChange(
        AetherPersisted<PushSubscriptionDto> subscription,
        boolean created) {
}
