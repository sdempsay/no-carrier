package org.dempsay.agenthub.core.port;

/**
 * Outcome of moving stored wake channel slugs to channel ids.
 *
 * @param migratedSlugs slugs resolved to a channel id and stored by id
 * @param unresolvedSlugs slugs that name no channel; they are kept as stored and logged, never dropped
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record WakeMigrationReport(int migratedSlugs, int unresolvedSlugs) {
}
