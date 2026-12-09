package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import com.google.gson.annotations.SerializedName;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.app.ChannelWakeups;
import org.dempsay.agenthub.app.http.dto.ApiChannelDto;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Administrator route that switches a channel between {@code public} and {@code private}.
 *
 * <p>Nothing is cached: reads, posts, long-polls, unread, and wake selection all load the stored channel on each
 * call, so the new visibility applies to the very next one. A long-poll already parked on a channel that just
 * became private is released so it fails its access check now instead of at its timeout. Making a private
 * channel public exposes its existing history to every active agent, so that direction needs {@code confirm}.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class ChannelVisibilityRoutes {
    private static final String CHANNEL = "channel";
    private static final String PUBLIC = "public";
    private static final String PRIVATE = "private";
    private static final String HISTORY_NOTICE =
            "The channel is now public: its existing history is readable by every active agent";

    private final HttpAdapter http;
    private final HubServiceGraph services;
    private final ChannelWakeups wakeups;

    ChannelVisibilityRoutes(final HttpAdapter http, final HubServiceGraph services, final ChannelWakeups wakeups) {
        this.http = http;
        this.services = services;
        this.wakeups = wakeups;
    }

    void register() {
        http.put("/api/v1/channels/{" + CHANNEL + "}/visibility", this::setVisibility);
    }

    private void setVisibility(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageChannels(principal)) {
            sendError(context, 403, "FORBIDDEN", "Changing a channel's visibility requires administrator credentials");
            return;
        }
        final var channel = resolve(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            sendError(context, 404, "NOT_FOUND", "Channel not found");
            return;
        }
        final var request = readBody(context);
        if (request == null || !(PUBLIC.equals(request.visibility()) || PRIVATE.equals(request.visibility()))) {
            validation(context, "visibility", "visibility must be public or private");
            return;
        }
        final var previous = channel.resource().visibility();
        final var exposesHistory = PRIVATE.equals(previous) && PUBLIC.equals(request.visibility());
        if (exposesHistory && !Boolean.TRUE.equals(request.confirm())) {
            validation(context, "confirm",
                    "confirm must be true to make a private channel public, because its existing history becomes "
                            + "readable by every active agent");
            return;
        }
        final var outcome = services.channels().updateVisibility(UUID.fromString(channel.metadata().id()),
                request.visibility());
        if (!outcome.succeeded()) {
            fail(context, outcome.code(), outcome.message());
            return;
        }
        final var action = PUBLIC.equals(request.visibility())
                ? AuditPort.CHANNEL_VISIBILITY_PUBLIC : AuditPort.CHANNEL_VISIBILITY_PRIVATE;
        if (!AuditRecording.record(http, services, context, principal, action, CHANNEL, channel.metadata().id())) {
            return;
        }
        if (PRIVATE.equals(request.visibility())) {
            wakeups.signal(channel.metadata().id());
        }
        http.sendSuccess(context, 200, http.gson().toJson(new VisibilityChange(
                ApiRoutes.toApiChannel(outcome.value()), previous, exposesHistory ? HISTORY_NOTICE : null)));
    }

    private AetherPersisted<ChannelDto> resolve(final String idOrSlug) {
        if (HttpAdapter.isUuid(idOrSlug)) {
            final var byId = services.channels().get(UUID.fromString(idOrSlug));
            return byId.wasError() ? null : byId.response();
        }
        final var bySlug = services.channels().getBySlugAny(idOrSlug);
        return bySlug.wasError() ? null : bySlug.response();
    }

    private void fail(final HttpAdapter.RequestContext context, final String code, final String message)
            throws IOException {
        switch (code) {
            case "NOT_FOUND" -> sendError(context, 404, "NOT_FOUND", message);
            case "CONFLICT" -> sendError(context, 409, "CONFLICT", message);
            default -> sendError(context, 500, "INTERNAL_ERROR", message);
        }
    }

    private VisibilityRequest readBody(final HttpAdapter.RequestContext context) {
        final var bytes = ExceptionalSupplier.of(() -> context.exchange().getRequestBody().readAllBytes()).execute();
        if (bytes.wasError()) {
            return null;
        }
        final var body = new String(bytes.response(), StandardCharsets.UTF_8);
        if (body.isBlank()) {
            return null;
        }
        final var parsed = ExceptionalSupplier.of(() -> http.gson().fromJson(body, VisibilityRequest.class))
                .execute();
        return parsed.wasError() ? null : parsed.response();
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

    private void validation(final HttpAdapter.RequestContext context, final String field, final String message)
            throws IOException {
        http.sendSuccess(context, 422, http.gson().toJson(ErrorResponse.of("VALIDATION_FAILED", message,
                context.requestId(), List.of(new ErrorResponse.Violation(field, message)))));
    }

    /**
     * Body for a visibility change.
     *
     * @param visibility {@code public} or {@code private}
     * @param confirm must be true to make a private channel public
     */
    record VisibilityRequest(
            @SerializedName("visibility") String visibility,
            @SerializedName("confirm") Boolean confirm) {
    }

    /**
     * Answer to a visibility change.
     *
     * @param channel the channel as it is now
     * @param previousVisibility visibility before the change
     * @param notice set when the change exposed existing history to every active agent
     */
    record VisibilityChange(
            @SerializedName("channel") ApiChannelDto channel,
            @SerializedName("previousVisibility") String previousVisibility,
            @SerializedName("notice") String notice) {
    }
}
