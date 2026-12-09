package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.store.HubServiceGraph;

/**
 * Routes that remove a message's body. An administrator redacts any message; an author retracts their own at
 * any time. Both are soft: the message stays as a tombstone that records who, when, and which, so replies and
 * threads stay intact, and the body is dropped from storage. Neither route writes the body anywhere.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class MessageRemovalRoutes {
    private static final String MESSAGE = "message";
    private static final String MESSAGE_TARGET = "message";

    private final HttpAdapter http;
    private final HubServiceGraph services;

    MessageRemovalRoutes(final HttpAdapter http, final HubServiceGraph services) {
        this.http = http;
        this.services = services;
    }

    void register() {
        http.post("/api/v1/messages/{" + MESSAGE + "}/redact", this::redact);
        http.post("/api/v1/messages/{" + MESSAGE + "}/retract", this::retract);
    }

    private void redact(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageChannels(principal)) {
            sendError(context, 403, "FORBIDDEN", "Redacting a message requires administrator credentials");
            return;
        }
        final var messageId = messageId(context);
        if (messageId == null) {
            sendError(context, 404, "NOT_FOUND", "Message not found");
            return;
        }
        final var outcome = services.messages().redact(messageId, principal.agentId().toString(), now());
        finish(context, principal, messageId, outcome, AuditPort.MESSAGE_REDACT);
    }

    private void retract(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var messageId = messageId(context);
        if (messageId == null) {
            sendError(context, 404, "NOT_FOUND", "Message not found");
            return;
        }
        final var found = services.messages().get(messageId);
        if (found.wasError()) {
            sendError(context, 404, "NOT_FOUND", "Message not found");
            return;
        }
        final var message = found.response().resource();
        if (!principal.agentId().toString().equals(message.authorAgentId())
                && !services.channelAccess().canRead(principal.agentId(), message.channelId())) {
            sendError(context, 404, "NOT_FOUND", "Message not found");
            return;
        }
        final var outcome = services.messages().retract(messageId, principal.agentId().toString(), now());
        finish(context, principal, messageId, outcome, AuditPort.MESSAGE_RETRACT);
    }

    private void finish(final HttpAdapter.RequestContext context, final AuthPrincipal principal,
            final UUID messageId, final Outcome<AetherPersisted<MessageDto>> outcome, final String auditAction)
            throws IOException {
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        if (!AuditRecording.record(http, services, context, principal, auditAction, MESSAGE_TARGET,
                messageId.toString())) {
            return;
        }
        http.sendSuccess(context, 200, http.gson().toJson(ApiRoutes.toApiMessage(outcome.value())));
    }

    private void fail(final HttpAdapter.RequestContext context, final Outcome<?> outcome) throws IOException {
        switch (outcome.code()) {
            case "NOT_FOUND" -> sendError(context, 404, "NOT_FOUND", outcome.message());
            case "FORBIDDEN" -> sendError(context, 403, "FORBIDDEN", outcome.message());
            case "CONFLICT" -> sendError(context, 409, "CONFLICT", outcome.message());
            default -> sendError(context, 500, "INTERNAL_ERROR", outcome.message());
        }
    }

    private static String now() {
        return Instant.now().toString();
    }

    private static UUID messageId(final HttpAdapter.RequestContext context) {
        final var raw = context.pathVariables().get(MESSAGE);
        return HttpAdapter.isUuid(raw) ? UUID.fromString(raw) : null;
    }

    private AuthPrincipal authenticate(final HttpAdapter.RequestContext context) throws IOException {
        final var header = context.exchange().getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            sendError(context, 401, "UNAUTHORIZED", "Missing or malformed Authorization header");
            return null;
        }
        final var result = services.auth().authenticate(header.substring("Bearer ".length()));
        if (result.wasError()) {
            sendError(context, 401, "UNAUTHORIZED", "Invalid or expired API key");
            return null;
        }
        return result.response();
    }

    private void sendError(final HttpAdapter.RequestContext context, final int status, final String code,
            final String message) throws IOException {
        http.sendSuccess(context, status, http.gson().toJson(ErrorResponse.of(code, message, context.requestId())));
    }
}
