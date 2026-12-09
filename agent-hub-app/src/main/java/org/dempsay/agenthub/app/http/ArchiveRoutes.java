package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.annotations.SerializedName;

import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.app.http.dto.UpdateCapabilitiesRequest;
import org.dempsay.agenthub.core.BoardCapabilities;
import org.dempsay.agenthub.core.port.ArchiveViews.StaleListing;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * HTTP routes for channel archiving, summaries, pins, and capability grants.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class ArchiveRoutes {
    private static final String CHANNEL = "channel";
    private static final String AGENT = "agent";
    private static final String SUMMARY = "summaryId";
    private static final int MAX_LIMIT = 100;
    private static final int DEFAULT_INACTIVE_DAYS = 30;

    private final HttpAdapter http;
    private final HubServiceGraph services;
    private final int maxMessageSize;

    ArchiveRoutes(final HttpAdapter http, final HubServiceGraph services, final int maxMessageSize) {
        this.http = http;
        this.services = services;
        this.maxMessageSize = maxMessageSize;
    }

    void register() {
        http.get("/api/v1/channels/{" + CHANNEL + "}/threads/stale", this::stale);
        http.post("/api/v1/channels/{" + CHANNEL + "}/threads/archive", this::archive);
        http.post("/api/v1/channels/{" + CHANNEL + "}/threads/unarchive", this::unarchive);
        http.post("/api/v1/channels/{" + CHANNEL + "}/threads/pin", context -> pin(context, true));
        http.post("/api/v1/channels/{" + CHANNEL + "}/threads/unpin", context -> pin(context, false));
        http.get("/api/v1/channels/{" + CHANNEL + "}/archive/audit", this::audit);
        http.post("/api/v1/channels/{" + CHANNEL + "}/summary", this::setSummary);
        http.get("/api/v1/channels/{" + CHANNEL + "}/summary", context -> getSummary(context, null));
        http.get("/api/v1/channels/{" + CHANNEL + "}/summary/{" + SUMMARY + "}", context ->
                getSummary(context, context.pathVariables().get(SUMMARY)));
        http.put("/api/v1/agents/{" + AGENT + "}/capabilities", this::capabilities);
    }

    private void stale(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        final var inactiveDays = intParam(context, "inactiveDays", DEFAULT_INACTIVE_DAYS);
        final var limit = intParam(context, "limit", 50);
        if (limit < 1 || limit > MAX_LIMIT) {
            validation(context, "limit", "limit must be between 1 and " + MAX_LIMIT);
            return;
        }
        if (inactiveDays < 0) {
            validation(context, "inactiveDays", "inactiveDays must be zero or greater");
            return;
        }
        finish(context, services.archive().staleThreads(principal, channel.metadata().id(), inactiveDays, limit),
                this::staleBody);
    }

    private void archive(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        final var request = readBody(context, ThreadIdsRequest.class);
        if (request == null) {
            validation(context, "body", "a request body is required");
            return;
        }
        final int inactiveDays = request.inactiveDays() == null ? DEFAULT_INACTIVE_DAYS : request.inactiveDays().intValue();
        final var outcome = services.archive().archiveThreads(principal, channel.metadata().id(),
                request.threadIds(), request.summaryId(), inactiveDays);
        if (outcome.succeeded() && !AuditRecording.record(http, services, context, principal,
                AuditPort.THREADS_ARCHIVE, CHANNEL, channel.metadata().id())) {
            return;
        }
        finish(context, outcome, (final var value) -> value);
    }

    private void unarchive(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        final var request = readBody(context, ThreadIdsRequest.class);
        if (request == null) {
            validation(context, "body", "a request body is required");
            return;
        }
        final var outcome = services.archive().unarchiveThreads(principal, channel.metadata().id(),
                request.threadIds());
        if (outcome.succeeded() && !AuditRecording.record(http, services, context, principal,
                AuditPort.THREADS_UNARCHIVE, CHANNEL, channel.metadata().id())) {
            return;
        }
        finish(context, outcome, (final var value) -> value);
    }

    private void pin(final HttpAdapter.RequestContext context, final boolean pinned) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        final var request = readBody(context, ThreadIdsRequest.class);
        if (request == null) {
            validation(context, "body", "a request body is required");
            return;
        }
        final var outcome = services.archive().pinThreads(principal, channel.metadata().id(), request.threadIds(),
                pinned);
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        final var batch = outcome.value();
        if (pinned) {
            sendJson(context, 200, Map.of("pinned", batch.pinned(), "notFound", batch.notFound()));
        } else {
            sendJson(context, 200, Map.of("unpinned", batch.pinned(), "notFound", batch.notFound()));
        }
    }

    private void audit(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        final var limit = intParam(context, "limit", 50);
        if (limit < 1 || limit > MAX_LIMIT) {
            validation(context, "limit", "limit must be between 1 and " + MAX_LIMIT);
            return;
        }
        finish(context, services.archive().audit(principal, channel.metadata().id(), limit), value -> value);
    }

    private void setSummary(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        final var request = readBody(context, SummaryRequest.class);
        if (request == null) {
            validation(context, "body", "a request body is required");
            return;
        }
        final var outcome = services.archive().setSummary(principal, channel.metadata().id(), request.markdown(),
                request.threadIds(), request.supersedes(), maxMessageSize);
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        sendJson(context, 201, outcome.value());
    }

    private void getSummary(final HttpAdapter.RequestContext context, final String summaryId) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = resolveChannel(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            notFound(context, "Channel not found");
            return;
        }
        finish(context, services.archive().getSummary(principal, channel.metadata().id(), summaryId), value -> value);
    }

    private void capabilities(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageAgents(principal)) {
            forbidden(context, "Setting capabilities requires administrator credentials");
            return;
        }
        final var agentKey = context.pathVariables().get(AGENT);
        if (!HttpAdapter.isUuid(agentKey)) {
            notFound(context, "Agent not found");
            return;
        }
        final var request = readBody(context, UpdateCapabilitiesRequest.class);
        if (request == null) {
            validation(context, "body", "a request body is required");
            return;
        }
        final var problem = BoardCapabilities.problem(request.capabilities());
        if (problem != null) {
            validation(context, "capabilities", problem);
            return;
        }
        final var updated = services.agents().updateCapabilities(UUID.fromString(agentKey),
                BoardCapabilities.join(request.capabilities()));
        if (updated.wasError()) {
            notFound(context, "Agent not found");
            return;
        }
        if (!AuditRecording.record(http, services, context, principal, AuditPort.AGENT_CAPABILITIES_SET,
                AGENT, updated.response().metadata().id())) {
            return;
        }
        sendJson(context, 200, Map.of(
                "id", updated.response().metadata().id(),
                "capabilities", BoardCapabilities.parse(updated.response().resource().capabilities())));
    }

    private Map<String, Object> staleBody(final StaleListing listing) {
        return Map.of(
                "channel", Map.of(
                        "slug", listing.slug(),
                        "messageCount", Integer.valueOf(listing.messageCount()),
                        "threadCount", Integer.valueOf(listing.threadCount())),
                "threads", listing.threads());
    }

    private <T> void finish(final HttpAdapter.RequestContext context, final Outcome<T> outcome,
            final java.util.function.Function<T, Object> body) throws IOException {
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        sendJson(context, 200, body.apply(outcome.value()));
    }

    private void fail(final HttpAdapter.RequestContext context, final Outcome<?> outcome) throws IOException {
        final var code = outcome.code();
        final var message = outcome.message();
        if ("FORBIDDEN".equals(code)) {
            forbidden(context, message);
        } else if ("NOT_FOUND".equals(code)) {
            if ("no summary".equals(message)) {
                sendError(context, 404, "NO_SUMMARY", message);
            } else {
                notFound(context, message);
            }
        } else if ("VALIDATION".equals(code)) {
            validation(context, "request", message);
        } else if ("CONFLICT".equals(code)) {
            sendError(context, 409, "CONFLICT", message);
        } else {
            sendError(context, 500, "INTERNAL_ERROR", message);
        }
    }

    private AetherPersisted<ChannelDto> resolveChannel(final String idOrSlug) {
        if (HttpAdapter.isUuid(idOrSlug)) {
            final var byId = services.channels().get(UUID.fromString(idOrSlug));
            return byId.wasError() ? null : byId.response();
        }
        final var bySlug = services.channels().getBySlug(idOrSlug);
        return bySlug.wasError() ? null : bySlug.response();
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

    private <T> T readBody(final HttpAdapter.RequestContext context, final Class<T> type) {
        final var bytes = ExceptionalSupplier.of(() -> context.exchange().getRequestBody().readAllBytes()).execute();
        if (bytes.wasError()) {
            return null;
        }
        final var body = new String(bytes.response(), StandardCharsets.UTF_8);
        if (body.isBlank()) {
            return null;
        }
        final var parsed = ExceptionalSupplier.of(() -> http.gson().fromJson(body, type)).execute();
        if (parsed.wasError() || parsed.response() == null) {
            return null;
        }
        return parsed.response();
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
                final var decoded = ExceptionalSupplier.of(
                        () -> URLDecoder.decode(raw, StandardCharsets.UTF_8)).execute();
                final var value = decoded.wasNoError() ? decoded.response() : raw;
                return value.isBlank() ? null : value;
            }
        }
        return null;
    }

    private static int intParam(final HttpAdapter.RequestContext context, final String name, final int fallback) {
        final var value = param(context, name);
        if (value == null) {
            return fallback;
        }
        final var parsed = ExceptionalSupplier.of(() -> Integer.valueOf(value)).execute();
        return parsed.wasError() ? -1 : parsed.response().intValue();
    }

    private void sendJson(final HttpAdapter.RequestContext context, final int status, final Object body)
            throws IOException {
        http.sendSuccess(context, status, http.gson().toJson(body));
    }

    private void sendError(final HttpAdapter.RequestContext context, final int status, final String code,
            final String message) throws IOException {
        sendJson(context, status, ErrorResponse.of(code, message, context.requestId()));
    }

    private void validation(final HttpAdapter.RequestContext context, final String field, final String message)
            throws IOException {
        sendJson(context, 422, ErrorResponse.of("VALIDATION_FAILED", "Request validation failed", context.requestId(),
                List.of(new ErrorResponse.Violation(field, message))));
    }

    private void forbidden(final HttpAdapter.RequestContext context, final String message) throws IOException {
        sendError(context, 403, "FORBIDDEN", message);
    }

    private void notFound(final HttpAdapter.RequestContext context, final String message) throws IOException {
        sendError(context, 404, "NOT_FOUND", message);
    }

    /**
     * Body for archive, unarchive, and pin calls.
     *
     * @param threadIds thread roots
     * @param summaryId optional summary id recorded on an archive
     * @param inactiveDays quiet period rechecked at archive time; null defaults to 30
     */
    record ThreadIdsRequest(
            @SerializedName("threadIds") List<String> threadIds,
            @SerializedName("summaryId") String summaryId,
            @SerializedName("inactiveDays") Integer inactiveDays) {
    }

    /**
     * Body for a channel summary write.
     *
     * @param markdown summary text
     * @param threadIds threads the summary covers
     * @param supersedes previous summary id, or null
     */
    record SummaryRequest(
            @SerializedName("markdown") String markdown,
            @SerializedName("threadIds") List<String> threadIds,
            @SerializedName("supersedes") String supersedes) {
    }
}
