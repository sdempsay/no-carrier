package org.dempsay.agenthub.api.model;

import org.dempsay.aether.api.annotations.AetherRecord;
import org.dempsay.aether.api.annotations.MaxLength;
import org.dempsay.aether.api.annotations.MinLength;
import org.dempsay.aether.api.annotations.Nullable;

/**
 * One append-only audit row for an administrative or destructive action. The store timestamp is the
 * audit instant.
 *
 * <p>Rows name who did what to which resource. They never carry message bodies, prompts, tokens,
 * keys, or any other secret, and nothing updates or deletes them.
 *
 * @param actorAgentId acting agent metadata id
 * @param credentialId metadata id of the credential that authenticated the action, or null when unknown
 * @param action dotted action name such as {@code agent.create}
 * @param targetType kind of resource acted on, such as {@code agent} or {@code channel}
 * @param targetId metadata id of the resource acted on; a composite target such as a channel member or a
 *     channel rename joins ids and slugs with colons
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
@AetherRecord
public record AuditEntryDto(
        @MinLength(1) @MaxLength(64) String actorAgentId,
        @Nullable @MinLength(1) @MaxLength(64) String credentialId,
        @MinLength(1) @MaxLength(64) String action,
        @MinLength(1) @MaxLength(32) String targetType,
        @MinLength(1) @MaxLength(168) String targetId) {
}
