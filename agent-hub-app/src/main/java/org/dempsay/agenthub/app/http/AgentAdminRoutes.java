package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.google.gson.annotations.SerializedName;

import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Administrator HTTP routes that suspend, revoke, and restore agents and credentials, and list every
 * agent with its state. Nothing here deletes an agent or a credential. A credential can be restored only
 * while it is the agent's current credential in revoked state; a rotated-away key stays revoked forever.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class AgentAdminRoutes {
    private static final String AGENT = "agent";
    private static final String CREDENTIAL = "credential";

    private final HttpAdapter http;
    private final HubServiceGraph services;

    AgentAdminRoutes(final HttpAdapter http, final HubServiceGraph services) {
        this.http = http;
        this.services = services;
    }

    void register() {
        http.put("/api/v1/agents/{" + AGENT + "}/lifecycle", this::setLifecycle);
        http.put("/api/v1/agents/{" + AGENT + "}/credentials/{" + CREDENTIAL + "}", this::setCredentialState);
        http.get("/api/v1/admin/agents", this::inventory);
    }

    private void setLifecycle(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageAgents(principal)) {
            forbidden(context, "Changing an agent's lifecycle requires administrator credentials");
            return;
        }
        final var agentId = pathId(context, AGENT);
        if (agentId == null) {
            notFound(context, "Agent not found");
            return;
        }
        final var request = readBody(context, LifecycleRequest.class);
        if (request == null || request.lifecycleState() == null) {
            validation(context, "lifecycleState", "lifecycleState is required");
            return;
        }
        final var outcome = services.lifecycle().setAgentState(agentId, request.lifecycleState());
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        final var state = outcome.value().resource().lifecycleState();
        if (!AuditRecording.record(http, services, context, principal, auditAction(state), AGENT,
                agentId.toString())) {
            return;
        }
        sendJson(context, 200, Map.of("id", agentId.toString(), "lifecycleState", state));
    }

    private static String auditAction(final String lifecycleState) {
        return switch (lifecycleState) {
            case "suspended" -> AuditPort.AGENT_SUSPEND;
            case "revoked" -> AuditPort.AGENT_REVOKE;
            default -> AuditPort.AGENT_REACTIVATE;
        };
    }

    private void setCredentialState(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageCredentials(principal)) {
            forbidden(context, "Changing a credential requires administrator credentials");
            return;
        }
        final var agentId = pathId(context, AGENT);
        final var credentialId = pathId(context, CREDENTIAL);
        if (agentId == null || credentialId == null) {
            notFound(context, "Credential not found");
            return;
        }
        final var request = readBody(context, CredentialStateRequest.class);
        if (request == null || request.state() == null) {
            validation(context, "state", "state is required");
            return;
        }
        final var outcome = services.lifecycle().setCredentialState(agentId, credentialId, request.state());
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        final var state = outcome.value().resource().state();
        final var action = "active".equals(state) ? AuditPort.CREDENTIAL_RESTORE : AuditPort.CREDENTIAL_REVOKE;
        if (!AuditRecording.record(http, services, context, principal, action, CREDENTIAL,
                credentialId.toString())) {
            return;
        }
        sendJson(context, 200, Map.of("id", credentialId.toString(), "agentId", agentId.toString(),
                "state", state));
    }

    private void inventory(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageAgents(principal)) {
            forbidden(context, "Reading the agent inventory requires administrator credentials");
            return;
        }
        final var listed = services.lifecycle().inventory();
        if (listed.wasError()) {
            sendError(context, 500, "INTERNAL_ERROR", "Failed to list agents");
            return;
        }
        sendJson(context, 200, Map.of("agents", listed.response()));
    }

    private void fail(final HttpAdapter.RequestContext context, final Outcome<?> outcome) throws IOException {
        final var code = outcome.code();
        if ("NOT_FOUND".equals(code)) {
            notFound(context, outcome.message());
        } else if ("VALIDATION".equals(code)) {
            validation(context, "request", outcome.message());
        } else if ("CONFLICT".equals(code)) {
            sendError(context, 409, "CONFLICT", outcome.message());
        } else {
            sendError(context, 500, "INTERNAL_ERROR", outcome.message());
        }
    }

    private static UUID pathId(final HttpAdapter.RequestContext context, final String name) {
        final var raw = context.pathVariables().get(name);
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
     * Body for an agent lifecycle change.
     *
     * @param lifecycleState {@code active}, {@code suspended}, or {@code revoked}
     */
    record LifecycleRequest(@SerializedName("lifecycleState") String lifecycleState) {
    }

    /**
     * Body for a credential state change.
     *
     * @param state {@code active} or {@code revoked}
     */
    record CredentialStateRequest(@SerializedName("state") String state) {
    }
}
