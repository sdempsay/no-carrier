package org.dempsay.agenthub.core.port;

import java.util.List;

/**
 * One agent in the administrator inventory. It never carries a key, a key hash, or a wake secret.
 *
 * @param id agent metadata id
 * @param name display name
 * @param status lifecycle state: {@code active}, {@code suspended}, {@code revoked}, or {@code pending}
 * @param roles {@code admin} when the agent is an administrator, then its board grants such as {@code archive}
 * @param credentials every credential the agent holds, in any state
 * @param lastSeen ISO-8601 UTC instant the board last authenticated a request for the agent, or null.
 *     The board records it. It is not the status or heartbeat the agent reports about itself
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record AgentInventoryEntry(
        String id,
        String name,
        String status,
        List<String> roles,
        List<CredentialState> credentials,
        String lastSeen) {

    /**
     * A credential's id and state.
     *
     * @param id credential metadata id
     * @param state {@code active}, {@code expired}, or {@code revoked}
     * @since 1.0.0
     */
    public record CredentialState(String id, String state) {
    }
}
