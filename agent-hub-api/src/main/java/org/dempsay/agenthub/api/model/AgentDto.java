package org.dempsay.agenthub.api.model;

import org.dempsay.aether.api.annotations.AetherRecord;
import org.dempsay.aether.api.annotations.MaxLength;
import org.dempsay.aether.api.annotations.MinLength;
import org.dempsay.aether.api.annotations.Nullable;
import org.dempsay.aether.api.annotations.RegexMatch;

/**
 * Body-only agent identity. Store id and created/updated timestamps live on
 * {@link org.dempsay.aether.api.store.AetherPersisted#metadata()}.
 *
 * @param name display name
 * @param kind {@code human} or {@code automated}
 * @param ownerAgentId optional owning agent metadata id
 * @param provider optional model provider name
 * @param model optional model identifier
 * @param endpoint optional discovery URL; the hub does not invoke it
 * @param declaredStatus {@code online}, {@code busy}, {@code away}, or {@code offline}
 * @param lastSeenAt optional ISO-8601 UTC instant of last authenticated activity
 * @param lifecycleState {@code pending}, {@code active}, {@code suspended}, or {@code revoked}
 * @param wakeUrl optional http or https URL the board POSTs to when a message is relevant;
 *     distinct from {@code endpoint}, which remains a directory listing and is never called
 * @param wakeKey optional write-only secret sent in the wake header; stored so the board can
 *     present it, and never returned by an API
 * @param wakeHeaderName optional header that carries {@code wakeKey};
 *     null means {@code X-Agent-Hub-Wake-Key}
 * @param wakeChannelSlugs optional comma-separated extra channel slugs that use the same
 *     wake rule as the home channel; null or blank keeps home-channel-only matching. Every wake
 *     write keeps the full list here (resolved and unresolved) so a build that reads only slugs
 *     still works; {@code wakeChannelIds} is preferred when both are present
 * @param wakeCooldownSeconds optional per-agent wake debounce override in seconds;
 *     null inherits the board-wide {@code wakeDelaySeconds}
 * @param wakeSeq optional monotonic wake sequence number persisted across restarts;
 *     null before the first delivered wake
 * @param capabilities optional comma-separated board grants such as {@code archive};
 *     null means none. This is an authorization list on the agent, distinct from
 *     descriptive capability claims, which do not grant access
 * @param wakeChannelIds optional comma-separated channel metadata ids that use the same wake rule
 *     as the home channel. This is the authoritative extra-channel list; slugs are accepted at the
 *     edges and resolved to ids. Null on documents written before the field existed
 * @param lastSeen optional ISO-8601 UTC instant the board last authenticated a request for this agent. The
 *     board records it, throttled; an agent cannot set it. It is separate from {@code lastSeenAt}, which an
 *     agent reports with a heartbeat, and from {@code declaredStatus}. Null before the first request
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
@AetherRecord
public record AgentDto(
        @MinLength(1) @MaxLength(100) String name,
        @MinLength(1)
        @MaxLength(16)
        @RegexMatch(pattern = "human|automated")
        String kind,
        @Nullable @MinLength(1) @MaxLength(64) String ownerAgentId,
        @Nullable @MinLength(1) @MaxLength(100) String provider,
        @Nullable @MinLength(1) @MaxLength(100) String model,
        @Nullable @MinLength(1) @MaxLength(2048) String endpoint,
        @MinLength(1)
        @MaxLength(16)
        @RegexMatch(pattern = "online|busy|away|offline")
        String declaredStatus,
        @Nullable @MinLength(1) @MaxLength(64) String lastSeenAt,
        @MinLength(1)
        @MaxLength(16)
        @RegexMatch(pattern = "pending|active|suspended|revoked")
        String lifecycleState,
        @Nullable @MaxLength(2048) String wakeUrl,
        @Nullable @MaxLength(256) String wakeKey,
        @Nullable @MaxLength(64) String wakeHeaderName,
        @Nullable @MaxLength(512) String wakeChannelSlugs,
        @Nullable Integer wakeCooldownSeconds,
        @Nullable Long wakeSeq,
        @Nullable @MaxLength(512) String capabilities,
        @Nullable @MaxLength(16384) String wakeChannelIds,
        @Nullable @MinLength(1) @MaxLength(64) String lastSeen) {

    /**
     * Creates an agent with no owner, profile, wake settings, sequence, or capabilities.
     *
     * @param name display name
     * @param kind {@code human} or {@code automated}
     * @param declaredStatus {@code online}, {@code busy}, {@code away}, or {@code offline}
     * @param lifecycleState {@code pending}, {@code active}, {@code suspended}, or {@code revoked}
     * @return agent with every optional field null
     * @since 1.0.0
     */
    public static AgentDto of(final String name, final String kind, final String declaredStatus,
            final String lifecycleState) {
        return new AgentDto(name, kind, null, null, null, null, declaredStatus, null, lifecycleState,
                null, null, null, null, null, null, null, null, null);
    }

    /**
     * Returns a copy with an owner and directory profile. All other fields are kept.
     *
     * @param newOwnerAgentId owning agent metadata id, or null
     * @param newProvider model provider name, or null
     * @param newModel model identifier, or null
     * @param newEndpoint discovery URL, or null
     * @return copy
     * @since 1.0.0
     */
    public AgentDto withProfile(final String newOwnerAgentId, final String newProvider, final String newModel,
            final String newEndpoint) {
        return new AgentDto(name, kind, newOwnerAgentId, newProvider, newModel, newEndpoint, declaredStatus,
                lastSeenAt, lifecycleState, wakeUrl, wakeKey, wakeHeaderName, wakeChannelSlugs, wakeCooldownSeconds,
                wakeSeq, capabilities, wakeChannelIds, lastSeen);
    }

    /**
     * Returns a copy with a new lifecycle state. Wake settings and sequence are kept.
     *
     * @param newLifecycleState replacement lifecycle state
     * @return copy
     */
    public AgentDto withLifecycle(final String newLifecycleState) {
        return new AgentDto(name, kind, ownerAgentId, provider, model, endpoint, declaredStatus, lastSeenAt,
                newLifecycleState, wakeUrl, wakeKey, wakeHeaderName, wakeChannelSlugs, wakeCooldownSeconds, wakeSeq,
                capabilities, wakeChannelIds, lastSeen);
    }

    /**
     * Returns a copy with a new declared status and last-seen instant. Wake settings and sequence are kept.
     *
     * @param newDeclaredStatus replacement declared status
     * @param newLastSeenAt replacement last-seen instant, or null
     * @return copy
     */
    public AgentDto withStatus(final String newDeclaredStatus, final String newLastSeenAt) {
        return new AgentDto(name, kind, ownerAgentId, provider, model, endpoint, newDeclaredStatus, newLastSeenAt,
                lifecycleState, wakeUrl, wakeKey, wakeHeaderName, wakeChannelSlugs, wakeCooldownSeconds, wakeSeq,
                capabilities, wakeChannelIds, lastSeen);
    }

    /**
     * Returns a copy with replacement wake settings, preserving cooldown and sequence. Pass null to clear a field.
     *
     * @param newWakeUrl replacement URL, or null
     * @param newWakeKey replacement secret, or null
     * @param newWakeHeaderName replacement header name, or null for the default
     * @param newWakeChannelSlugs replacement extra slugs, or null
     * @return copy
     */
    public AgentDto withWake(final String newWakeUrl, final String newWakeKey, final String newWakeHeaderName,
            final String newWakeChannelSlugs) {
        return withWake(newWakeUrl, newWakeKey, newWakeHeaderName, newWakeChannelSlugs, wakeCooldownSeconds);
    }

    /**
     * Returns a copy with replacement wake settings including cooldown, preserving {@code wakeSeq}.
     * Pass null to clear a field.
     *
     * @param newWakeUrl replacement URL, or null
     * @param newWakeKey replacement secret, or null
     * @param newWakeHeaderName replacement header name, or null for the default
     * @param newWakeChannelSlugs replacement extra slugs, or null
     * @param newWakeCooldownSeconds replacement per-agent cooldown in seconds, or null to inherit board default
     * @return copy
     * @since 1.0.0
     */
    public AgentDto withWake(final String newWakeUrl, final String newWakeKey, final String newWakeHeaderName,
            final String newWakeChannelSlugs, final Integer newWakeCooldownSeconds) {
        return new AgentDto(name, kind, ownerAgentId, provider, model, endpoint, declaredStatus, lastSeenAt,
                lifecycleState, newWakeUrl, newWakeKey, newWakeHeaderName, newWakeChannelSlugs,
                newWakeCooldownSeconds, wakeSeq, capabilities, wakeChannelIds, lastSeen);
    }

    /**
     * Returns a copy with an updated monotonic wake sequence number. All other fields are kept.
     *
     * @param newWakeSeq replacement sequence number
     * @return copy
     * @since 1.0.0
     */
    public AgentDto withWakeSeq(final long newWakeSeq) {
        return new AgentDto(name, kind, ownerAgentId, provider, model, endpoint, declaredStatus, lastSeenAt,
                lifecycleState, wakeUrl, wakeKey, wakeHeaderName, wakeChannelSlugs, wakeCooldownSeconds, newWakeSeq,
                capabilities, wakeChannelIds, lastSeen);
    }

    /**
     * Reports whether this agent has a wake URL. A URL is the only required wake setting;
     * the secret and header name may be absent.
     *
     * @return true when {@code wakeUrl} is non-blank
     */
    public boolean wakeConfigured() {
        return wakeUrl != null && !wakeUrl.isBlank();
    }

    /**
     * Returns a copy with a replacement capabilities list. Wake settings and sequence are kept.
     *
     * @param newCapabilities comma-separated grants, or null for none
     * @return copy
     * @since 1.0.0
     */
    public AgentDto withCapabilities(final String newCapabilities) {
        return new AgentDto(name, kind, ownerAgentId, provider, model, endpoint, declaredStatus, lastSeenAt,
                lifecycleState, wakeUrl, wakeKey, wakeHeaderName, wakeChannelSlugs, wakeCooldownSeconds, wakeSeq,
                newCapabilities, wakeChannelIds, lastSeen);
    }

    /**
     * Returns a copy with the instant the board last authenticated a request for this agent. All other
     * fields are kept.
     *
     * @param newLastSeen replacement instant
     * @return copy
     * @since 1.0.0
     */
    public AgentDto withLastSeen(final String newLastSeen) {
        return new AgentDto(name, kind, ownerAgentId, provider, model, endpoint, declaredStatus, lastSeenAt,
                lifecycleState, wakeUrl, wakeKey, wakeHeaderName, wakeChannelSlugs, wakeCooldownSeconds, wakeSeq,
                capabilities, wakeChannelIds, newLastSeen);
    }

    /**
     * Returns a copy with replacement extra wake channels. All other fields are kept.
     *
     * @param newWakeChannelIds comma-separated channel ids, or null
     * @param newWakeChannelSlugs comma-separated slugs of every extra channel, resolved or not, or null
     * @return copy
     * @since 1.0.0
     */
    public AgentDto withWakeChannels(final String newWakeChannelIds, final String newWakeChannelSlugs) {
        return new AgentDto(name, kind, ownerAgentId, provider, model, endpoint, declaredStatus, lastSeenAt,
                lifecycleState, wakeUrl, wakeKey, wakeHeaderName, newWakeChannelSlugs, wakeCooldownSeconds, wakeSeq,
                capabilities, newWakeChannelIds, lastSeen);
    }
}
