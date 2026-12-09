package org.dempsay.agenthub.core.port;

import java.util.Optional;
import java.util.UUID;

import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Administrator settings for wake pings.
 *
 * <p>The secret never appears on {@link WakeSettingsView}. {@link #credentials(UUID)}
 * exists so the sender can present it, and its result must not be written to a
 * response or a log.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface WakeSettingsPort {
    /**
     * Reads the safe view of one agent's wake settings.
     *
     * @param agentId agent id
     * @return the view, or failure when the agent does not exist
     */
    ExceptionalResponse<WakeSettingsView> view(UUID agentId);

    /**
     * Stores a wake URL and, optionally, a secret and header name.
     *
     * <p>A null secret or header leaves the stored value in place. A blank secret
     * clears the secret. A blank header name returns the agent to the default header.
     *
     * @param agentId agent id
     * @param wakeUrl http or https URL
     * @param wakeKey secret, null to keep, blank to clear
     * @param wakeHeaderName header name, null to keep, blank for the default
     * @param wakeChannelSlugs extra slugs, null to keep, blank to clear
     * @return the safe view, or failure
     */
    ExceptionalResponse<WakeSettingsView> replace(UUID agentId, String wakeUrl, String wakeKey, String wakeHeaderName,
            String wakeChannelSlugs);

    /**
     * Stores replacement wake settings including optional per-agent cooldown override.
     *
     * @param agentId agent id
     * @param update replacement fields
     * @return the safe view, or failure
     * @since 1.0.0
     */
    ExceptionalResponse<WakeSettingsView> replace(UUID agentId, WakeSettingsUpdate update);

    /**
     * Replaces only the extra wake channels. The URL, secret, header name, and cooldown are kept, so
     * this works whether or not a wake URL is stored.
     *
     * <p>This does not check who may read the channels. The caller does that.
     *
     * @param agentId agent id
     * @param wakeChannelSlugs extra slugs, null or blank to clear
     * @return the safe view, or failure when the slugs are malformed or the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<WakeSettingsView> replaceChannels(UUID agentId, String wakeChannelSlugs);

    /**
     * Removes the URL, secret, header name, extra slugs, and cooldown override.
     * The agent's monotonic {@code wakeSeq} is preserved.
     *
     * @param agentId agent id
     * @return the safe view, or failure when the agent does not exist
     */
    ExceptionalResponse<WakeSettingsView> clear(UUID agentId);

    /**
     * Returns the stored debounce delay, or the default of 30 when none is stored.
     *
     * @return delay in seconds, 0 through 300
     */
    int delaySeconds();

    /**
     * Returns the effective debounce delay for a specific agent: its per-agent
     * {@code wakeCooldownSeconds} when configured, otherwise the board-wide {@link #delaySeconds()}.
     *
     * @param agentId agent id
     * @return effective delay in seconds
     * @since 1.0.0
     */
    int effectiveDelaySeconds(UUID agentId);

    /**
     * Allocates the next monotonic wake sequence number for an agent, starting at 1.
     *
     * @param agentId agent id
     * @return allocated sequence number, or failure when the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<Long> nextSeq(UUID agentId);

    /**
     * Stores the debounce delay.
     *
     * @param seconds 0 through 300; 0 sends on the next scheduler turn
     * @return the stored delay, or failure when {@code seconds} is outside 0..300
     */
    ExceptionalResponse<Integer> setDelaySeconds(int seconds);

    /**
     * Returns the URL and secret the sender should present.
     *
     * <p>Empty when the agent is missing or has no wake URL. Do not log or serialize
     * the result; {@link WakeCredentials#toString()} is redacted, and the accessor
     * values are not.
     *
     * @param agentId agent id
     * @return delivery material, or empty
     */
    Optional<WakeCredentials> credentials(UUID agentId);

    /**
     * Moves every agent's stored extra wake channel slugs to channel ids.
     *
     * <p>Idempotent: a slug that resolves is stored by id and removed from the slug list, so a second
     * run finds nothing to do. A slug that names no channel stays in the slug list and is logged.
     * Slugs are never reused, so resolving a slug of a deleted channel is safe.
     *
     * @return what was migrated and what was left, or failure when the agent store cannot be read
     * @since 1.0.0
     */
    ExceptionalResponse<WakeMigrationReport> migrateChannelKeys();

    /**
     * Brings every agent's stored wake channel list up to date after a channel changed its slug.
     *
     * <p>Wake matching is keyed by channel id, so nothing here is needed for pings to keep arriving. This keeps
     * the slug list in step: an agent that lists the channel, by id or by its old slug, gets the id added if it
     * was missing and the old slug replaced by the channel's current slug. Agents that do not list the channel
     * are not touched. Idempotent.
     *
     * @param channelId id of the renamed channel
     * @param oldSlug the slug the channel had before
     * @return how many agents were rewritten, or failure when the agents or the channel cannot be read or
     *     written
     * @since 1.0.0
     */
    ExceptionalResponse<Integer> channelRenamed(String channelId, String oldSlug);
}
