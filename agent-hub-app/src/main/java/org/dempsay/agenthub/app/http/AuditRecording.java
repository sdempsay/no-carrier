package org.dempsay.agenthub.app.http;

import java.io.IOException;

import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.store.HubServiceGraph;

/**
 * Appends an audit row for an action that already succeeded, and answers with an error when the row
 * cannot be stored so the gap is visible instead of silent.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class AuditRecording {
    private AuditRecording() {
    }

    /**
     * Records one audit row.
     *
     * @param http adapter used to write a failure response
     * @param services service graph
     * @param context request being answered
     * @param principal authenticated actor
     * @param action dotted action name
     * @param targetType kind of resource acted on
     * @param targetId id of the resource acted on
     * @return true when recorded; false when a 500 response has already been written
     * @throws IOException when the failure response cannot be written
     */
    static boolean record(final HttpAdapter http, final HubServiceGraph services,
            final HttpAdapter.RequestContext context, final AuthPrincipal principal, final String action,
            final String targetType, final String targetId) throws IOException {
        if (tryRecord(services, principal, action, targetType, targetId)) {
            return true;
        }
        http.sendSuccess(context, 500, http.gson().toJson(ErrorResponse.of(
                "INTERNAL_ERROR", "The action completed but its audit entry could not be stored",
                context.requestId())));
        return false;
    }

    /**
     * Attempts one audit row without writing any response.
     *
     * @param services service graph
     * @param principal authenticated actor
     * @param action dotted action name
     * @param targetType kind of resource acted on
     * @param targetId id of the resource acted on
     * @return true when recorded; false when the row could not be stored and no response was written
     */
    static boolean tryRecord(final HubServiceGraph services, final AuthPrincipal principal, final String action,
            final String targetType, final String targetId) {
        return services.audit().record(principal, action, targetType, targetId).wasNoError();
    }
}
