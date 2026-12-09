package org.dempsay.agenthub.core.port;

import java.util.UUID;

/**
 * Authenticated principal returned after successful credential validation.
 *
 * @param agentId the authenticated agent's metadata id
 * @param isAdmin whether this principal has administrator privileges
 * @param credentialId metadata id of the credential that authenticated the call, or null when not known
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record AuthPrincipal(
        UUID agentId,
        boolean isAdmin,
        String credentialId) {

    /**
     * Creates a principal that is not tied to a known credential.
     *
     * @param agentId the agent's metadata id
     * @param isAdmin whether this principal has administrator privileges
     */
    public AuthPrincipal(final UUID agentId, final boolean isAdmin) {
        this(agentId, isAdmin, null);
    }
}
