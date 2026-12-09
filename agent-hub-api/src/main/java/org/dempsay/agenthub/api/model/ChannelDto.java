package org.dempsay.agenthub.api.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.dempsay.aether.api.annotations.AetherRecord;
import org.dempsay.aether.api.annotations.MaxLength;
import org.dempsay.aether.api.annotations.MinLength;
import org.dempsay.aether.api.annotations.Nullable;
import org.dempsay.aether.api.annotations.RegexMatch;
import org.dempsay.aether.api.annotations.Unique;

/**
 * Body-only channel. Store id and created timestamp live on
 * {@link org.dempsay.aether.api.store.AetherPersisted#metadata()}.
 *
 * <p>Slugs are URL-safe, globally unique, and never reused: archiving or deleting a channel keeps its slug.
 * An administrator can rename a channel's slug. The old slug is kept in {@code previousSlugs}, still resolves to
 * the channel, and stays reserved for good. Display names may change.
 *
 * <p>Archived and deleted are independent, undoable states. An archived channel is read-only and hidden
 * from default lists; a deleted channel is frozen and hidden until an administrator restores it. Older
 * documents omit the archive fields, and a missing value means not archived.
 *
 * @param slug URL-safe identifier, globally unique; an administrator can rename it
 * @param name display name
 * @param visibility {@code public} or {@code private}
 * @param createdByAgentId creating agent metadata id
 * @param deleted whether the channel is frozen/hidden from normal discovery;
 *     {@link Boolean} because Aether builders currently null-check every component
 * @param deletedAt optional ISO-8601 UTC deletion instant
 * @param deletedByAgentId optional deleting agent metadata id
 * @param restoredAt optional ISO-8601 UTC restoration instant
 * @param restoredByAgentId optional restoring agent metadata id
 * @param agentInstructions optional advisory instructions for agents
 * @param archived whether the channel is read-only and hidden from default lists; null means false
 * @param archivedAt optional ISO-8601 UTC archive instant
 * @param archivedByAgentId optional archiving agent metadata id
 * @param previousSlugs optional comma-separated slugs this channel used to have, oldest first; they resolve to the
 *     channel and are reserved forever. Aether records cannot store collections, so this is a string. Older
 *     documents omit it, and a missing value means the channel was never renamed
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
@AetherRecord
public record ChannelDto(
        @MinLength(1)
        @MaxLength(64)
        @RegexMatch(pattern = "[a-z0-9]+(?:-[a-z0-9]+)*")
        @Unique
        String slug,
        @MinLength(1) @MaxLength(100) String name,
        @MinLength(1)
        @MaxLength(16)
        @RegexMatch(pattern = "public|private")
        String visibility,
        @MinLength(1) @MaxLength(64) String createdByAgentId,
        Boolean deleted,
        @Nullable @MinLength(1) @MaxLength(64) String deletedAt,
        @Nullable @MinLength(1) @MaxLength(64) String deletedByAgentId,
        @Nullable @MinLength(1) @MaxLength(64) String restoredAt,
        @Nullable @MinLength(1) @MaxLength(64) String restoredByAgentId,
        @Nullable @MinLength(1) @MaxLength(600) String agentInstructions,
        @Nullable Boolean archived,
        @Nullable @MinLength(1) @MaxLength(64) String archivedAt,
        @Nullable @MinLength(1) @MaxLength(64) String archivedByAgentId,
        @Nullable @MaxLength(65536) String previousSlugs) {

    /**
     * Reports whether the channel is archived.
     *
     * @return true when archived
     * @since 1.0.0
     */
    public boolean isArchived() {
        return Boolean.TRUE.equals(archived);
    }

    /**
     * Reports whether the channel is soft-deleted.
     *
     * @return true when deleted
     * @since 1.0.0
     */
    public boolean isDeleted() {
        return Boolean.TRUE.equals(deleted);
    }

    /**
     * Returns a copy that is archived. Nothing else changes, and the slug stays.
     *
     * @param at archive instant
     * @param byAgentId archiving agent
     * @return archived copy
     * @since 1.0.0
     */
    public ChannelDto archive(final String at, final String byAgentId) {
        return new ChannelDto(slug, name, visibility, createdByAgentId, deleted, deletedAt, deletedByAgentId,
                restoredAt, restoredByAgentId, agentInstructions, Boolean.TRUE, at, byAgentId, previousSlugs);
    }

    /**
     * Returns a copy that is no longer archived.
     *
     * @return unarchived copy
     * @since 1.0.0
     */
    public ChannelDto unarchive() {
        return new ChannelDto(slug, name, visibility, createdByAgentId, deleted, deletedAt, deletedByAgentId,
                restoredAt, restoredByAgentId, agentInstructions, Boolean.FALSE, null, null, previousSlugs);
    }

    /**
     * Returns a copy with another visibility. Nothing else changes, and the slug stays.
     *
     * @param newVisibility {@code public} or {@code private}
     * @return copy with the new visibility
     * @since 1.0.0
     */
    public ChannelDto withVisibility(final String newVisibility) {
        return new ChannelDto(slug, name, newVisibility, createdByAgentId, deleted, deletedAt, deletedByAgentId,
                restoredAt, restoredByAgentId, agentInstructions, archived, archivedAt, archivedByAgentId,
                previousSlugs);
    }

    /**
     * Returns a copy that is no longer deleted. The deletion record is cleared and the restoration is noted.
     *
     * @param at restoration instant
     * @param byAgentId restoring agent
     * @return restored copy
     * @since 1.0.0
     */
    public ChannelDto restore(final String at, final String byAgentId) {
        return new ChannelDto(slug, name, visibility, createdByAgentId, Boolean.FALSE, null, null, at, byAgentId,
                agentInstructions, archived, archivedAt, archivedByAgentId, previousSlugs);
    }

    /**
     * Lists the slugs this channel used to have.
     *
     * @return old slugs, oldest first; empty when the channel was never renamed
     * @since 1.0.0
     */
    public List<String> aliases() {
        if (Objects.isNull(previousSlugs) || previousSlugs.isBlank()) {
            return List.of();
        }
        final var found = new ArrayList<String>();
        for (final var part : previousSlugs.split(",")) {
            if (!part.isBlank()) {
                found.add(part);
            }
        }
        return List.copyOf(found);
    }

    /**
     * Reports whether a slug is this channel's current slug or one it used to have.
     *
     * @param candidate slug to test
     * @return true when the channel answers to {@code candidate}
     * @since 1.0.0
     */
    public boolean answersTo(final String candidate) {
        return slug.equals(candidate) || aliases().contains(candidate);
    }

    /**
     * Returns a copy with a new slug and optionally a new display name. The current slug is appended to the
     * previous slugs, so it keeps resolving to this channel and stays reserved.
     *
     * @param newSlug the new slug
     * @param newName the new display name, or null to keep the current one
     * @return renamed copy
     * @since 1.0.0
     */
    public ChannelDto rename(final String newSlug, final String newName) {
        final var kept = new ArrayList<>(aliases());
        kept.add(slug);
        return new ChannelDto(newSlug, Objects.isNull(newName) ? name : newName, visibility, createdByAgentId,
                deleted, deletedAt, deletedByAgentId, restoredAt, restoredByAgentId, agentInstructions, archived,
                archivedAt, archivedByAgentId, String.join(",", kept));
    }
}
