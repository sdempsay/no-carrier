package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.store.HubServiceGraph;

/**
 * Administrator routes that archive, unarchive, soft-delete, and restore a channel. Every change is soft and
 * undoable, and a channel's slug stays with it for good, so nothing here frees a slug for reuse.
 *
 * <p>An archived channel is read-only and hidden from default lists. A deleted channel is frozen and hidden
 * until restored. The two states are independent. Channels are addressed by id or slug, including a deleted
 * channel's slug.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class ChannelLifecycleRoutes {
    private static final String CHANNEL = "channel";

    private final HttpAdapter http;
    private final HubServiceGraph services;

    ChannelLifecycleRoutes(final HttpAdapter http, final HubServiceGraph services) {
        this.http = http;
        this.services = services;
    }

    void register() {
        http.post("/api/v1/channels/{" + CHANNEL + "}/archive", this::archive);
        http.post("/api/v1/channels/{" + CHANNEL + "}/unarchive", this::unarchive);
        http.delete("/api/v1/channels/{" + CHANNEL + "}", this::delete);
        http.post("/api/v1/channels/{" + CHANNEL + "}/restore", this::restore);
    }

    private void archive(final HttpAdapter.RequestContext context) throws IOException {
        change(context, AuditPort.CHANNEL_ARCHIVE, (final UUID id, final AuthPrincipal principal) ->
                services.channels().archive(id, principal.agentId().toString(), now()));
    }

    private void unarchive(final HttpAdapter.RequestContext context) throws IOException {
        change(context, AuditPort.CHANNEL_UNARCHIVE, (final UUID id, final AuthPrincipal principal) ->
                services.channels().unarchive(id));
    }

    private void restore(final HttpAdapter.RequestContext context) throws IOException {
        change(context, AuditPort.CHANNEL_RESTORE, (final UUID id, final AuthPrincipal principal) ->
                services.channels().restore(id, principal.agentId().toString(), now()));
    }

    private void delete(final HttpAdapter.RequestContext context) throws IOException {
        change(context, AuditPort.CHANNEL_DELETE, (final UUID id, final AuthPrincipal principal) -> {
            final var current = services.channels().get(id);
            if (current.wasError()) {
                return Outcome.fail("NOT_FOUND", "Channel not found");
            }
            if (current.response().resource().isDeleted()) {
                return Outcome.fail("CONFLICT", "The channel is already deleted");
            }
            final var deleted = services.channels().delete(id, principal.agentId().toString(), now());
            return deleted.wasError()
                    ? Outcome.fail("INTERNAL", "Failed to delete the channel")
                    : Outcome.ok(deleted.response());
        });
    }

    private void change(final HttpAdapter.RequestContext context, final String auditAction, final Change change)
            throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageChannels(principal)) {
            sendError(context, 403, "FORBIDDEN", "Changing a channel's state requires administrator credentials");
            return;
        }
        final var channel = resolve(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            sendError(context, 404, "NOT_FOUND", "Channel not found");
            return;
        }
        final var outcome = change.apply(UUID.fromString(channel.metadata().id()), principal);
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        if (!AuditRecording.record(http, services, context, principal, auditAction, CHANNEL,
                channel.metadata().id())) {
            return;
        }
        http.sendSuccess(context, 200, http.gson().toJson(ApiRoutes.toApiChannel(outcome.value())));
    }

    private AetherPersisted<ChannelDto> resolve(final String idOrSlug) {
        if (HttpAdapter.isUuid(idOrSlug)) {
            final var byId = services.channels().get(UUID.fromString(idOrSlug));
            return byId.wasError() ? null : byId.response();
        }
        final var bySlug = services.channels().getBySlugAny(idOrSlug);
        return bySlug.wasError() ? null : bySlug.response();
    }

    private void fail(final HttpAdapter.RequestContext context, final Outcome<?> outcome) throws IOException {
        switch (outcome.code()) {
            case "NOT_FOUND" -> sendError(context, 404, "NOT_FOUND", outcome.message());
            case "CONFLICT" -> sendError(context, 409, "CONFLICT", outcome.message());
            default -> sendError(context, 500, "INTERNAL_ERROR", outcome.message());
        }
    }

    private static String now() {
        return Instant.now().toString();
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

    @FunctionalInterface
    private interface Change {
        Outcome<AetherPersisted<ChannelDto>> apply(UUID channelId, AuthPrincipal principal);
    }
}
