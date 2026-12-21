package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.app.http.dto.ThreadStateRequest;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.store.HubServiceGraph;

/**
 * Thread tracking: an author's headline, explicit state, and waiting-on identity on thread roots, plus
 * a cross-channel catch-up listing. State is written at post time and edited here; it is never
 * inferred, so reads stay deterministic filtering with no summarization.
 *
 * <p>Updating a thread is a write, so it requires {@code canPost} on the thread's channel, not just
 * read access. Catch-up lists only threads in channels the caller can read; private threads never leak
 * across that check.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
final class ThreadStateRoutes {
    private static final String MESSAGE = "message";
    private static final String MESSAGE_TARGET = "thread";
    private static final int MAX_LIMIT = 100;
    private static final int DEFAULT_LIMIT = 50;

    private final HttpAdapter http;
    private final HubServiceGraph services;

    ThreadStateRoutes(final HttpAdapter http, final HubServiceGraph services) {
        this.http = http;
        this.services = services;
    }

    void register() {
        http.put("/api/v1/messages/{" + MESSAGE + "}/thread-state", this::updateThreadState);
        http.get("/api/v1/threads", this::listThreads);
    }

    private void updateThreadState(final HttpAdapter.RequestContext context) throws IOException {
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
        // A state change is a write to the channel: read access is not enough.
        if (!services.channelAccess().canPost(principal.agentId(), message.channelId())) {
            if (services.channelAccess().canRead(principal.agentId(), message.channelId())) {
                sendError(context, 403, "FORBIDDEN", "Updating a thread requires posting access to its channel");
            } else {
                sendError(context, 404, "NOT_FOUND", "Message not found");
            }
            return;
        }
        final var request = readBody(context);
        if (request == null) {
            validationFailed(context, "threadState", "Provide at least one of threadState, waitingOn, headline");
            return;
        }
        // Blank stays blank here so the core can tell "clear this" apart from "leave this alone".
        final var outcome = services.messages().updateThreadState(messageId, request.threadState(),
                request.waitingOn(), request.headline());
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        http.sendSuccess(context, 200, http.gson().toJson(ApiRoutes.toApiMessage(outcome.value())));
    }

    private void listThreads(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var state = param(context, "state");
        if (state != null && !state.isBlank() && !MessageDto.THREAD_STATES.contains(state.trim())) {
            validationFailed(context, "state", "state must be one of open, waiting, decided, done");
            return;
        }
        final var waitingOn = param(context, "waitingOn");
        final var limit = intParam(context, "limit", DEFAULT_LIMIT);
        if (limit < 1 || limit > MAX_LIMIT) {
            validationFailed(context, "limit", "limit must be between 1 and " + MAX_LIMIT);
            return;
        }
        final var roots = services.messages().listThreadRoots(state, waitingOn, limit,
                channelId -> services.channelAccess().canRead(principal.agentId(), channelId));
        if (roots.wasError()) {
            sendError(context, 500, "INTERNAL_ERROR", "Failed to list threads");
            return;
        }
        // Channel scoping happens in the core query, before sorting and limiting, so private threads
        // never crowd out visible ones.
        final var visible = roots.response().stream()
                .map(ApiRoutes::toApiMessage)
                .collect(Collectors.toList());
        http.sendSuccess(context, 200, http.gson().toJson(visible));
    }

    private ThreadStateRequest readBody(final HttpAdapter.RequestContext context) {
        final String body;
        try {
            body = new String(context.exchange().getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (final IOException e) {
            return null;
        }
        if (body.isBlank()) {
            return null;
        }
        try {
            return http.gson().fromJson(body, ThreadStateRequest.class);
        } catch (final com.google.gson.JsonParseException e) {
            return null;
        }
    }

    private void fail(final HttpAdapter.RequestContext context, final Outcome<?> outcome) throws IOException {
        switch (outcome.code()) {
            case "NOT_FOUND" -> sendError(context, 404, "NOT_FOUND", outcome.message());
            case "FORBIDDEN" -> sendError(context, 403, "FORBIDDEN", outcome.message());
            case "CONFLICT" -> sendError(context, 409, "CONFLICT", outcome.message());
            case "VALIDATION" ->
                validationFailed(context, "threadState", outcome.message());
            default -> sendError(context, 500, "INTERNAL_ERROR", outcome.message());
        }
    }

    private static UUID messageId(final HttpAdapter.RequestContext context) {
        final var raw = context.pathVariables().get(MESSAGE);
        return HttpAdapter.isUuid(raw) ? UUID.fromString(raw) : null;
    }

    private static String param(final HttpAdapter.RequestContext context, final String name) {
        final var query = context.exchange().getRequestURI().getRawQuery();
        if (query == null) {
            return null;
        }
        for (final var pair : query.split("&")) {
            final var index = pair.indexOf('=');
            if (index > 0 && pair.substring(0, index).equals(name)) {
                final var raw = pair.substring(index + 1);
                try {
                    final var decoded = java.net.URLDecoder.decode(raw, java.nio.charset.StandardCharsets.UTF_8);
                    return decoded.isBlank() ? null : decoded;
                } catch (final IllegalArgumentException e) {
                    return raw.isBlank() ? null : raw;
                }
            }
        }
        return null;
    }

    private static int intParam(final HttpAdapter.RequestContext context, final String name, final int fallback) {
        final var value = param(context, name);
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (final NumberFormatException e) {
            return -1;
        }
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

    private void validationFailed(final HttpAdapter.RequestContext context, final String field, final String problem)
            throws IOException {
        sendError(context, 422, "VALIDATION_FAILED", "Request validation failed",
                List.of(new ErrorResponse.Violation(field, problem)));
    }

    private void sendError(final HttpAdapter.RequestContext context, final int status, final String code,
            final String message) throws IOException {
        sendError(context, status, code, message, List.of());
    }

    private void sendError(final HttpAdapter.RequestContext context, final int status, final String code,
            final String message, final List<ErrorResponse.Violation> violations) throws IOException {
        final var error = violations.isEmpty()
                ? ErrorResponse.of(code, message, context.requestId())
                : ErrorResponse.of(code, message, context.requestId(), violations);
        http.sendSuccess(context, status, http.gson().toJson(error));
    }
}
