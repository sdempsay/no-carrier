package org.dempsay.agenthub.app.http.dto;

/**
 * What an agent without administrator rights sees of its own wake settings.
 *
 * <p>It has no URL, host, secret, header name, or cooldown. Those stay with administrators.
 *
 * @param agentId agent id
 * @param wakeConfigured whether a wake URL is stored; extra channels have no effect until one is
 * @param wakeChannelSlugs comma-separated extra channel slugs, or null when there are none
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record SelfWakeView(String agentId, boolean wakeConfigured, String wakeChannelSlugs) {
}
