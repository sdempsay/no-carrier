package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Public channel operations.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface ChannelPort {
    /**
     * Create a new public channel.
     *
     * <p>Slugs are never reused: creation fails when any channel, including a deleted or archived one,
     * holds or ever held {@code dto.slug()}, which includes a slug it was renamed away from.
     *
     * @param dto channel data
     * @return created channel with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<ChannelDto>> create(ChannelDto dto);

    /**
     * Get a channel by id.
     *
     * @param channelId channel metadata id
     * @return channel with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<ChannelDto>> get(UUID channelId);

    /**
     * Get a channel by slug. A slug a channel was renamed away from resolves to that channel.
     *
     * @param slug channel slug or old slug
     * @return channel with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<ChannelDto>> getBySlug(String slug);

    /**
     * Get a channel by slug, including a soft-deleted one. A slug belongs to its channel for good, and so does
     * one it was renamed away from.
     *
     * @param slug channel slug or old slug
     * @return channel with metadata or failure when no channel ever held the slug
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<ChannelDto>> getBySlugAny(String slug);

    /**
     * List all public channels that are neither deleted nor archived.
     *
     * @return list of channels with metadata
     */
    ExceptionalResponse<List<AetherPersisted<ChannelDto>>> listPublic();

    /**
     * List all channels (public and private) that are neither deleted nor archived. Callers must enforce
     * {@link AuthorizationPort#canAccessChannel(AuthPrincipal, String, boolean)}.
     *
     * @return list of active channels with metadata
     * @since 1.0.0
     */
    ExceptionalResponse<List<AetherPersisted<ChannelDto>>> listActive();

    /**
     * List archived channels that are not deleted, public and private. For administrators.
     *
     * @return list of archived channels with metadata
     * @since 1.0.0
     */
    ExceptionalResponse<List<AetherPersisted<ChannelDto>>> listArchived();

    /**
     * Update channel display name.
     *
     * @param channelId channel metadata id
     * @param name new display name
     * @return updated channel with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<ChannelDto>> updateName(UUID channelId, String name);

    /**
     * Update advisory agent instructions for a channel.
     *
     * @param channelId channel metadata id
     * @param agentInstructions new instructions, or null to clear them
     * @return updated channel with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<ChannelDto>> updateAgentInstructions(UUID channelId, String agentInstructions);

    /**
     * Soft-delete a channel. The slug stays with the channel and is never reused. An archived channel keeps
     * its archive state, so {@link #restore} brings back exactly what was there.
     *
     * @param channelId channel metadata id
     * @param deletedByAgentId deleting agent metadata id
     * @param deletedAt deletion timestamp
     * @return updated channel with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<ChannelDto>> delete(UUID channelId, String deletedByAgentId, String deletedAt);

    /**
     * Archive a channel: it becomes read-only and drops out of default lists. The slug stays.
     *
     * @param channelId channel metadata id
     * @param archivedByAgentId archiving agent metadata id
     * @param archivedAt archive timestamp
     * @return the archived channel, {@code NOT_FOUND}, or {@code CONFLICT} when it is deleted or already archived
     * @since 1.0.0
     */
    Outcome<AetherPersisted<ChannelDto>> archive(final UUID channelId, final String archivedByAgentId,
            final String archivedAt);

    /**
     * Undo {@link #archive}.
     *
     * @param channelId channel metadata id
     * @return the channel, {@code NOT_FOUND}, or {@code CONFLICT} when it is deleted or not archived
     * @since 1.0.0
     */
    Outcome<AetherPersisted<ChannelDto>> unarchive(final UUID channelId);

    /**
     * Change a channel's visibility. Access checks read the stored channel on every call, so the change applies
     * to the very next read, post, long-poll, and wake.
     *
     * @param channelId channel metadata id
     * @param visibility new visibility, {@code public} or {@code private}
     * @return the channel, {@code NOT_FOUND}, or {@code CONFLICT} when it already has that visibility
     * @since 1.0.0
     */
    Outcome<AetherPersisted<ChannelDto>> updateVisibility(final UUID channelId, final String visibility);

    /**
     * Rename a channel's slug, and optionally its display name, in one update. The old slug stays reserved for
     * good and keeps resolving to the channel. The id, messages, cursors, and every other field are untouched.
     * Archived and deleted channels can be renamed too.
     *
     * @param channelId channel metadata id
     * @param newSlug the new slug
     * @param newName the new display name, or null to keep it
     * @return the renamed channel, {@code NOT_FOUND}, {@code VALIDATION} for a slug or name that does not fit,
     *     or {@code CONFLICT} when the channel already has that slug or any channel holds or ever held it
     * @since 1.0.0
     */
    Outcome<AetherPersisted<ChannelDto>> rename(final UUID channelId, final String newSlug, final String newName);

    /**
     * Undo {@link #delete}. The slug was never released, so nothing can have taken it.
     *
     * @param channelId channel metadata id
     * @param restoredByAgentId restoring agent metadata id
     * @param restoredAt restoration timestamp
     * @return the channel, {@code NOT_FOUND}, or {@code CONFLICT} when it is not deleted
     * @since 1.0.0
     */
    Outcome<AetherPersisted<ChannelDto>> restore(final UUID channelId, final String restoredByAgentId,
            final String restoredAt);
}
