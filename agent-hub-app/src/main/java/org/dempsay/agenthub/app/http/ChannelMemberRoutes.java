package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.google.gson.annotations.SerializedName;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.ChannelMembershipDto;
import org.dempsay.agenthub.app.ChannelWakeups;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.ChannelMembershipPort;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Routes that list, add, change, and remove the members of a channel.
 *
 * <p>An administrator or an active owner of the channel may use them; anyone else is {@code 403}. A removal is
 * a soft revoke and adding the agent again writes a new record. The membership is read from the store on every
 * request, so a removal applies to the member's next read, post, unread, wake, and to a long-poll already
 * parked on the channel, which is released and rechecked at once. Each add, role change, and removal is
 * audited: the action name carries the roles and the target is the channel and member ids.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class ChannelMemberRoutes {
    private static final String CHANNEL = "channel";
    private static final String AGENT = "agent";
    private static final Set<String> ROLES = Set.of(ChannelMembershipPort.OWNER, ChannelMembershipPort.MODERATOR,
            ChannelMembershipPort.MEMBER);

    private final HttpAdapter http;
    private final HubServiceGraph services;
    private final ChannelWakeups wakeups;

    ChannelMemberRoutes(final HttpAdapter http, final HubServiceGraph services, final ChannelWakeups wakeups) {
        this.http = http;
        this.services = services;
        this.wakeups = wakeups;
    }

    void register() {
        http.get("/api/v1/channels/{" + CHANNEL + "}/members", this::list);
        http.put("/api/v1/channels/{" + CHANNEL + "}/members/{" + AGENT + "}", this::set);
        http.delete("/api/v1/channels/{" + CHANNEL + "}/members/{" + AGENT + "}", this::remove);
    }

    private void list(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = allowedChannel(context, principal);
        if (channel == null) {
            return;
        }
        final var includeRevoked = queryParam(context, "includeRevoked");
        if (Objects.nonNull(includeRevoked) && !"true".equals(includeRevoked) && !"false".equals(includeRevoked)) {
            validation(context, "includeRevoked", "includeRevoked must be true or false");
            return;
        }
        final var listed = services.memberships().list(channel.metadata().id(), "true".equals(includeRevoked));
        if (listed.wasError()) {
            sendError(context, 500, "INTERNAL_ERROR", "Failed to list the channel members");
            return;
        }
        http.sendSuccess(context, 200, http.gson().toJson(new MemberList(
                listed.response().stream().map(ChannelMemberRoutes::view).toList())));
    }

    private void set(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = allowedChannel(context, principal);
        if (channel == null) {
            return;
        }
        final var agentId = agentId(context);
        if (agentId == null) {
            sendError(context, 404, "NOT_FOUND", "Agent not found");
            return;
        }
        final var request = readBody(context);
        if (request == null || request.role() == null || !ROLES.contains(request.role())) {
            validation(context, "role", "role must be owner, moderator, or member");
            return;
        }
        final var channelId = channel.metadata().id();
        final var outcome = services.memberships().setRole(channelId, agentId, request.role(),
                principal.agentId().toString());
        if (!outcome.succeeded()) {
            sendError(context, 500, "INTERNAL_ERROR", outcome.message());
            return;
        }
        final var change = outcome.value();
        if (change.created() || !request.role().equals(change.previousRole())) {
            final var action = change.created()
                    ? AuditPort.CHANNEL_MEMBER_ADD + "." + request.role()
                    : AuditPort.CHANNEL_MEMBER_ROLE + "." + change.previousRole() + "." + request.role();
            if (!AuditRecording.record(http, services, context, principal, action, AuditPort.CHANNEL_MEMBER_TARGET,
                    channelId + ":" + agentId)) {
                return;
            }
        }
        http.sendSuccess(context, change.created() ? 201 : 200, http.gson().toJson(new MemberChange(
                view(change.membership()), change.previousRole())));
    }

    private void remove(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channel = allowedChannel(context, principal);
        if (channel == null) {
            return;
        }
        final var agentId = agentId(context);
        if (agentId == null) {
            sendError(context, 404, "NOT_FOUND", "The agent is not an active member of the channel");
            return;
        }
        final var channelId = channel.metadata().id();
        final var outcome = services.memberships().remove(channelId, agentId, principal.agentId().toString());
        if (!outcome.succeeded()) {
            if ("NOT_FOUND".equals(outcome.code())) {
                sendError(context, 404, "NOT_FOUND", outcome.message());
            } else {
                sendError(context, 500, "INTERNAL_ERROR", outcome.message());
            }
            return;
        }
        final var change = outcome.value();
        if (!AuditRecording.record(http, services, context, principal,
                AuditPort.CHANNEL_MEMBER_REMOVE + "." + change.previousRole(), AuditPort.CHANNEL_MEMBER_TARGET,
                channelId + ":" + agentId)) {
            return;
        }
        wakeups.signal(channelId);
        http.sendSuccess(context, 200, http.gson().toJson(new MemberChange(
                view(change.membership()), change.previousRole())));
    }

    private AetherPersisted<ChannelDto> allowedChannel(final HttpAdapter.RequestContext context,
            final AuthPrincipal principal) throws IOException {
        final var channel = resolve(context.pathVariables().get(CHANNEL));
        if (channel == null || channel.resource().isDeleted() && !principal.isAdmin()) {
            sendError(context, 404, "NOT_FOUND", "Channel not found");
            return null;
        }
        if (!services.authorization().canManageMembers(principal, channel.metadata().id())) {
            sendError(context, 403, "FORBIDDEN",
                    "Managing channel members requires administrator credentials or channel ownership");
            return null;
        }
        return channel;
    }

    private static String queryParam(final HttpAdapter.RequestContext context, final String name) {
        final var query = context.exchange().getRequestURI().getRawQuery();
        if (Objects.isNull(query)) {
            return null;
        }
        for (final var pair : query.split("&")) {
            final var index = pair.indexOf('=');
            if (index > 0 && pair.substring(0, index).equals(name)) {
                return pair.substring(index + 1);
            }
        }
        return null;
    }

    private UUID agentId(final HttpAdapter.RequestContext context) {
        final var raw = context.pathVariables().get(AGENT);
        if (!HttpAdapter.isUuid(raw)) {
            return null;
        }
        final var id = UUID.fromString(raw);
        return services.agents().get(id).wasError() ? null : id;
    }

    private AetherPersisted<ChannelDto> resolve(final String idOrSlug) {
        if (HttpAdapter.isUuid(idOrSlug)) {
            final var byId = services.channels().get(UUID.fromString(idOrSlug));
            return byId.wasError() ? null : byId.response();
        }
        final var bySlug = services.channels().getBySlugAny(idOrSlug);
        return bySlug.wasError() ? null : bySlug.response();
    }

    private RoleRequest readBody(final HttpAdapter.RequestContext context) {
        final var bytes = ExceptionalSupplier.of(() -> context.exchange().getRequestBody().readAllBytes()).execute();
        if (bytes.wasError()) {
            return null;
        }
        final var body = new String(bytes.response(), StandardCharsets.UTF_8);
        if (body.isBlank()) {
            return null;
        }
        final var parsed = ExceptionalSupplier.of(() -> http.gson().fromJson(body, RoleRequest.class)).execute();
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

    private static MemberView view(final AetherPersisted<ChannelMembershipDto> row) {
        final var member = row.resource();
        return new MemberView(row.metadata().id(), member.channelId(), member.agentId(), member.role(),
                member.addedByAgentId(), row.metadata().createdAt().toString(), member.revokedAt(),
                member.revokedByAgentId(), member.isActive());
    }

    /**
     * Body for adding a member or changing a role.
     *
     * @param role {@code owner}, {@code moderator}, or {@code member}
     */
    record RoleRequest(@SerializedName("role") String role) {
    }

    /**
     * One membership record.
     *
     * @param id membership record id
     * @param channelId channel metadata id
     * @param agentId member agent id
     * @param role member role
     * @param addedByAgentId agent that added the member
     * @param addedAt when the record was written
     * @param revokedAt when the membership was revoked, if it was
     * @param revokedByAgentId who revoked it, if it was
     * @param active whether the membership is in force
     */
    record MemberView(
            @SerializedName("id") String id,
            @SerializedName("channelId") String channelId,
            @SerializedName("agentId") String agentId,
            @SerializedName("role") String role,
            @SerializedName("addedByAgentId") String addedByAgentId,
            @SerializedName("addedAt") String addedAt,
            @SerializedName("revokedAt") String revokedAt,
            @SerializedName("revokedByAgentId") String revokedByAgentId,
            @SerializedName("active") boolean active) {
    }

    /**
     * Answer to listing members.
     *
     * @param members memberships, oldest first
     */
    record MemberList(@SerializedName("members") List<MemberView> members) {
    }

    /**
     * Answer to an add, role change, or removal.
     *
     * @param member the membership as it is now
     * @param previousRole role held before the change, or null for a new member
     */
    record MemberChange(
            @SerializedName("member") MemberView member,
            @SerializedName("previousRole") String previousRole) {
    }
}
