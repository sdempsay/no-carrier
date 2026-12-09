package org.dempsay.agenthub.core.port;

import java.util.List;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Agent registry operations.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface AgentRegistryPort {
    /**
     * Create a new agent.
     *
     * @param dto agent data (excluding metadata)
     * @return created agent with id and metadata, or failure
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> create(AgentDto dto);

    /**
     * Get an agent by id.
     *
     * @param agentId agent metadata id
     * @return agent with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> get(UUID agentId);

    /**
     * List all agents.
     *
     * @return list of agents with metadata
     */
    ExceptionalResponse<List<AetherPersisted<AgentDto>>> list();

    /**
     * Update agent lifecycle state.
     *
     * @param agentId agent metadata id
     * @param lifecycleState new state: pending, active, suspended, revoked
     * @return updated agent with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> updateLifecycle(UUID agentId, String lifecycleState);

    /**
     * Update agent status and last seen timestamp.
     *
     * @param agentId agent metadata id
     * @param declaredStatus new declared status
     * @param lastSeenAt ISO-8601 UTC timestamp
     * @return updated agent with metadata or failure
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> updateStatus(UUID agentId, String declaredStatus, String lastSeenAt);

    /**
     * Replaces an agent's wake settings. Other fields are kept.
     *
     * <p>Null clears the corresponding field. The secret is stored so the board can
     * present it later; callers must not return it from an API.
     *
     * @param agentId agent metadata id
     * @param wakeUrl wake URL, or null to clear
     * @param wakeKey wake secret, or null to clear
     * @param wakeHeaderName header name, or null for the default
     * @param wakeChannelSlugs extra slugs, or null
     * @return updated agent, or failure when the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> updateWake(UUID agentId, String wakeUrl, String wakeKey,
            String wakeHeaderName, String wakeChannelSlugs);

    /**
     * Replaces an agent's wake settings including per-agent cooldown override. Other fields
     * and {@code wakeSeq} are kept.
     *
     * @param agentId agent metadata id
     * @param wakeUrl wake URL, or null to clear
     * @param wakeKey wake secret, or null to clear
     * @param wakeHeaderName header name, or null for the default
     * @param wakeChannelSlugs extra slugs, or null
     * @param wakeCooldownSeconds per-agent cooldown override in seconds, or null to inherit board default
     * @return updated agent, or failure when the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> updateWake(UUID agentId, String wakeUrl, String wakeKey,
            String wakeHeaderName, String wakeChannelSlugs, Integer wakeCooldownSeconds);

    /**
     * Replaces an agent's wake settings including the resolved extra channel ids. Other fields and
     * {@code wakeSeq} are kept.
     *
     * @param agentId agent metadata id
     * @param wakeUrl wake URL, or null to clear
     * @param wakeKey wake secret, or null to clear
     * @param wakeHeaderName header name, or null for the default
     * @param wakeChannelSlugs the full extra slug list, resolved or not, or null
     * @param wakeChannelIds extra channel ids, or null
     * @param wakeCooldownSeconds per-agent cooldown override in seconds, or null to inherit board default
     * @return updated agent, or failure when the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> updateWake(UUID agentId, String wakeUrl, String wakeKey,
            String wakeHeaderName, String wakeChannelSlugs, String wakeChannelIds, Integer wakeCooldownSeconds);

    /**
     * Replaces an agent's wake delivery settings and keeps its extra wake channels as they are stored at the
     * moment of the write, so a concurrent change to the channels is not lost. Other fields and
     * {@code wakeSeq} are kept.
     *
     * @param agentId agent metadata id
     * @param wakeUrl wake URL, or null to clear
     * @param wakeKey wake secret, or null to clear
     * @param wakeHeaderName header name, or null for the default
     * @param wakeCooldownSeconds per-agent cooldown override in seconds, or null to inherit board default
     * @return updated agent, or failure when the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> updateWakeDelivery(UUID agentId, String wakeUrl, String wakeKey,
            String wakeHeaderName, Integer wakeCooldownSeconds);

    /**
     * Replaces only an agent's extra wake channels. Other fields are kept.
     *
     * @param agentId agent metadata id
     * @param wakeChannelIds extra channel ids, or null
     * @param wakeChannelSlugs the full extra slug list, resolved or not, or null
     * @return updated agent, or failure when the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> updateWakeChannels(UUID agentId, String wakeChannelIds,
            String wakeChannelSlugs);

    /**
     * Atomically increments and persists an agent's monotonic wake sequence number, starting at 1.
     *
     * @param agentId agent metadata id
     * @return the newly allocated sequence number, or failure when the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<Long> incrementWakeSeq(UUID agentId);

    /**
     * Replaces an agent's board capability grants. Other fields are kept.
     *
     * @param agentId agent metadata id
     * @param capabilities comma-separated grants, or null for none
     * @return updated agent, or failure when the agent does not exist
     * @since 1.0.0
     */
    ExceptionalResponse<AetherPersisted<AgentDto>> updateCapabilities(UUID agentId, String capabilities);
}
