package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.google.gson.annotations.SerializedName;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.app.http.dto.ApiChannelDto;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Administrator routes that rename a channel's slug and list the old slugs it still answers to.
 *
 * <p>The channel id never changes, so messages, threads, read cursors, archive state, and wake lists keyed by id
 * are untouched. The old slug is kept on the channel, resolves to it on every route that takes a slug, and is
 * reserved for good: no channel, new or existing, can take it. Stored wake slug lists are rewritten to the new
 * slug.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class ChannelRenameRoutes {
    private static final String CHANNEL = "channel";

    private final HttpAdapter http;
    private final HubServiceGraph services;

    ChannelRenameRoutes(final HttpAdapter http, final HubServiceGraph services) {
        this.http = http;
        this.services = services;
    }

    void register() {
        http.post("/api/v1/channels/{" + CHANNEL + "}/rename", this::rename);
        http.get("/api/v1/channels/{" + CHANNEL + "}/aliases", this::aliases);
    }

    private void rename(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = administrator(context);
        if (principal == null) {
            return;
        }
        final var channel = resolve(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            sendError(context, 404, "NOT_FOUND", "Channel not found");
            return;
        }
        final var request = readBody(context);
        if (request == null || Objects.isNull(request.slug()) || request.slug().isBlank()) {
            validation(context, "slug", "slug is required");
            return;
        }
        final var channelId = channel.metadata().id();
        final var oldSlug = channel.resource().slug();
        final var newName = Objects.isNull(request.name()) || request.name().isBlank() ? null : request.name();
        final var outcome = services.channels().rename(UUID.fromString(channelId), request.slug().trim(), newName);
        if (!outcome.succeeded()) {
            switch (outcome.code()) {
                case "NOT_FOUND" -> sendError(context, 404, "NOT_FOUND", outcome.message());
                case "CONFLICT" -> sendError(context, 409, "CONFLICT", outcome.message());
                case "VALIDATION" -> validation(context, "slug", outcome.message());
                default -> sendError(context, 500, "INTERNAL_ERROR", outcome.message());
            }
            return;
        }
        final var renamed = outcome.value().resource();
        if (!AuditRecording.record(http, services, context, principal, AuditPort.CHANNEL_RENAME,
                AuditPort.CHANNEL_RENAME_TARGET, channelId + ":" + oldSlug + ":" + renamed.slug())) {
            return;
        }
        if (Objects.nonNull(newName) && !newName.trim().equals(channel.resource().name())
                && !AuditRecording.record(http, services, context, principal, AuditPort.CHANNEL_UPDATE, CHANNEL,
                        channelId)) {
            return;
        }
        if (services.wakeSettings().channelRenamed(channelId, oldSlug).wasError()) {
            sendError(context, 500, "INTERNAL_ERROR",
                    "The channel was renamed but its agents' wake channel lists could not be updated");
            return;
        }
        http.sendSuccess(context, 200, http.gson().toJson(new Renamed(ApiRoutes.toApiChannel(outcome.value()),
                oldSlug, renamed.aliases())));
    }

    private void aliases(final HttpAdapter.RequestContext context) throws IOException {
        if (administrator(context) == null) {
            return;
        }
        final var channel = resolve(context.pathVariables().get(CHANNEL));
        if (channel == null) {
            sendError(context, 404, "NOT_FOUND", "Channel not found");
            return;
        }
        http.sendSuccess(context, 200, http.gson().toJson(new Aliases(channel.metadata().id(),
                channel.resource().slug(), channel.resource().aliases())));
    }

    private AuthPrincipal administrator(final HttpAdapter.RequestContext context) throws IOException {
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
        if (!services.authorization().canManageChannels(result.response())) {
            sendError(context, 403, "FORBIDDEN", "Renaming a channel requires administrator credentials");
            return null;
        }
        return result.response();
    }

    private AetherPersisted<ChannelDto> resolve(final String idOrSlug) {
        if (HttpAdapter.isUuid(idOrSlug)) {
            final var byId = services.channels().get(UUID.fromString(idOrSlug));
            return byId.wasError() ? null : byId.response();
        }
        final var bySlug = services.channels().getBySlugAny(idOrSlug);
        return bySlug.wasError() ? null : bySlug.response();
    }

    private RenameRequest readBody(final HttpAdapter.RequestContext context) {
        final var bytes = ExceptionalSupplier.of(() -> context.exchange().getRequestBody().readAllBytes()).execute();
        if (bytes.wasError()) {
            return null;
        }
        final var body = new String(bytes.response(), StandardCharsets.UTF_8);
        if (body.isBlank()) {
            return null;
        }
        final var parsed = ExceptionalSupplier.of(() -> http.gson().fromJson(body, RenameRequest.class)).execute();
        return parsed.wasError() ? null : parsed.response();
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
     * Body for a rename.
     *
     * @param slug the new slug
     * @param name optional new display name
     */
    record RenameRequest(
            @SerializedName("slug") String slug,
            @SerializedName("name") String name) {
    }

    /**
     * Answer to a rename.
     *
     * @param channel the channel as it is now
     * @param previousSlug the slug it had before this rename
     * @param aliases every old slug the channel answers to, oldest first
     */
    record Renamed(
            @SerializedName("channel") ApiChannelDto channel,
            @SerializedName("previousSlug") String previousSlug,
            @SerializedName("aliases") List<String> aliases) {
    }

    /**
     * Answer to an alias listing.
     *
     * @param channelId channel id
     * @param slug the channel's current slug
     * @param aliases every old slug the channel answers to, oldest first
     */
    record Aliases(
            @SerializedName("channelId") String channelId,
            @SerializedName("slug") String slug,
            @SerializedName("aliases") List<String> aliases) {
    }
}
