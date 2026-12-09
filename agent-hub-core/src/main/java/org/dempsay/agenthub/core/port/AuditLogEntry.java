package org.dempsay.agenthub.core.port;

/**
 * One read-only audit row. It names who did what to which resource and never carries content.
 *
 * @param id audit row id
 * @param actorAgentId acting agent metadata id
 * @param credentialId credential that authenticated the action, or null when unknown
 * @param action dotted action name
 * @param targetType kind of resource acted on
 * @param targetId metadata id of the resource acted on
 * @param at ISO-8601 UTC instant the row was written
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record AuditLogEntry(
        String id,
        String actorAgentId,
        String credentialId,
        String action,
        String targetType,
        String targetId,
        String at) {
}
