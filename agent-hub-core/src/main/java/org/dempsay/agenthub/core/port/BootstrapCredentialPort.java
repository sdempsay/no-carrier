package org.dempsay.agenthub.core.port;

import java.util.UUID;

import org.dempsay.utils.exceptional.api.ExceptionalResponse;

/**
 * Bootstrap and administrative credential operations.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public interface BootstrapCredentialPort {
    /**
     * Initialize the first administrator with a one-time key. Should only be
     * called when no administrator exists.
     *
     * @param administratorName name for the administrator agent
     * @param plaintextKey the one-time API key (printed once, never stored)
     * @return credential with id and metadata, or failure
     */
    ExceptionalResponse<UUID> initializeAdmin(String administratorName, String plaintextKey);

    /**
     * Check if an administrator agent exists.
     *
     * <p>A failure means the agent store could not be read, which is not the same as
     * "no administrator exists": callers must not bootstrap an administrator on a
     * failure, because the store may already hold one behind the unreadable document.
     *
     * @return {@code true} if an administrator exists, {@code false} if none does, or
     *         failure when the agent store cannot be read
     */
    ExceptionalResponse<Boolean> adminExists();
}
