package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import com.google.gson.annotations.SerializedName;

import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Routes that rotate an API key: an administrator rotates any agent's credential, and an agent rotates
 * the credential it authenticated with.
 *
 * <p>The server generates the replacement key, the core revokes the old credential in the same
 * operation, and the answer carries the new plaintext key exactly once together with the new
 * credential's metadata. The key is never logged, audited, or echoed after that answer. The audit row
 * holds the actor, the agent, and the old and new credential ids only.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class CredentialRotationRoutes {
    private static final Logger LOG = Logger.getLogger(CredentialRotationRoutes.class.getName());
    private static final String AGENT = "agent";
    private static final String CREDENTIAL = "credential";
    private static final int MAX_LABEL = 100;

    private final HttpAdapter http;
    private final HubServiceGraph services;

    CredentialRotationRoutes(final HttpAdapter http, final HubServiceGraph services) {
        this.http = http;
        this.services = services;
    }

    void register() {
        http.post("/api/v1/agents/{" + AGENT + "}/credentials/{" + CREDENTIAL + "}/rotate", this::rotateAsAdmin);
        http.post("/api/v1/agents/me/credentials/rotate", this::rotateOwn);
    }

    private void rotateAsAdmin(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        if (!services.authorization().canManageCredentials(principal)) {
            forbidden(context, "Rotating a credential requires administrator credentials");
            return;
        }
        final var agentId = pathId(context, AGENT);
        final var credentialId = pathId(context, CREDENTIAL);
        if (agentId == null || credentialId == null) {
            notFound(context, "Credential not found");
            return;
        }
        rotate(context, principal, agentId, credentialId);
    }

    private void rotateOwn(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var credentialId = credentialIdOf(principal);
        if (credentialId == null) {
            sendError(context, 500, "INTERNAL_ERROR", "The authenticated credential is not known");
            return;
        }
        rotate(context, principal, principal.agentId(), credentialId);
    }

    private void rotate(final HttpAdapter.RequestContext context, final AuthPrincipal principal, final UUID agentId,
            final UUID credentialId) throws IOException {
        final var label = readLabel(context);
        if (label.invalid()) {
            return;
        }
        if (label.value() != null && label.value().length() > MAX_LABEL) {
            validation(context, "label", "label must be at most " + MAX_LABEL + " characters");
            return;
        }
        final var apiKey = UUID.randomUUID().toString().replace("-", "");
        final var outcome = services.lifecycle().rotateCredential(agentId, credentialId, label.value(), apiKey);
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        final var rotated = outcome.value();
        final var newCredentialId = rotated.metadata().id();
        // Unlike other audited actions, a failed audit row must not fail this answer: the old
        // credential is already revoked, so a 500 would strand the caller without the new key.
        if (!AuditRecording.tryRecord(services, principal, AuditPort.CREDENTIAL_ROTATE,
                AuditPort.CREDENTIAL_ROTATE_TARGET,
                agentId.toString() + ":" + credentialId.toString() + ":" + newCredentialId)) {
            LOG.warning("credential rotation audit entry could not be stored for agent " + agentId
                    + " credential " + credentialId + " replacement " + newCredentialId);
        }
        final var resource = rotated.resource();
        final var view = new CredentialView(newCredentialId, resource.agentId(), resource.label(), resource.state(),
                rotated.metadata().createdAt() == null ? null : rotated.metadata().createdAt().toString(),
                resource.expiresAt(), resource.isCurrent());
        sendJson(context, 200, new RotationResponse(apiKey, newCredentialId, agentId.toString(),
                credentialId.toString(), view));
    }

    private void fail(final HttpAdapter.RequestContext context, final Outcome<?> outcome) throws IOException {
        final var code = outcome.code();
        if ("NOT_FOUND".equals(code)) {
            notFound(context, outcome.message());
        } else if ("VALIDATION".equals(code)) {
            validation(context, "label", outcome.message());
        } else if ("CONFLICT".equals(code)) {
            sendError(context, 409, "CONFLICT", outcome.message());
        } else {
            sendError(context, 500, "INTERNAL_ERROR", outcome.message());
        }
    }

    private static UUID credentialIdOf(final AuthPrincipal principal) {
        final var raw = principal.credentialId();
        return raw == null || !HttpAdapter.isUuid(raw) ? null : UUID.fromString(raw);
    }

    private static UUID pathId(final HttpAdapter.RequestContext context, final String name) {
        final var raw = context.pathVariables().get(name);
        return HttpAdapter.isUuid(raw) ? UUID.fromString(raw) : null;
    }

    /**
     * Reads the optional rotation body. A blank body is an ordinary rotation with no new label; a body
     * that is not JSON, or not an object with a string label, is a validation failure.
     */
    private LabelRead readLabel(final HttpAdapter.RequestContext context) throws IOException {
        final var bytes = ExceptionalSupplier.of(() -> context.exchange().getRequestBody().readAllBytes()).execute();
        if (bytes.wasError()) {
            validation(context, "body", "the request body could not be read");
            return LabelRead.failed();
        }
        final var body = new String(bytes.response(), StandardCharsets.UTF_8);
        if (body.isBlank()) {
            return new LabelRead(null, false);
        }
        final var parsed = ExceptionalSupplier.of(() -> http.gson().fromJson(body, RotateRequest.class)).execute();
        if (parsed.wasError()) {
            validation(context, "body", "the request body must be a JSON object");
            return LabelRead.failed();
        }
        final var request = parsed.response();
        final var label = request == null || request.label() == null ? null : request.label().trim();
        return new LabelRead(label == null || label.isBlank() ? null : label, false);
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
     * Body for a rotation.
     *
     * @param label optional label for the replacement credential; blank keeps the old label
     */
    record RotateRequest(@SerializedName("label") String label) {
    }

    private record LabelRead(String value, boolean invalid) {
        static LabelRead failed() {
            return new LabelRead(null, true);
        }
    }

    /**
     * Answer to a rotation. The plaintext key appears here and nowhere else: it is shown once, to the
     * caller who asked for the rotation, and only a hash of it is stored.
     *
     * @param apiKey the new plaintext key, shown exactly once
     * @param credentialId metadata id of the new credential
     * @param agentId metadata id of the owning agent
     * @param oldCredentialId metadata id of the credential that was rotated away and revoked
     * @param credential metadata of the new credential, without its hash
     */
    record RotationResponse(
            @SerializedName("apiKey") String apiKey,
            @SerializedName("credentialId") String credentialId,
            @SerializedName("agentId") String agentId,
            @SerializedName("oldCredentialId") String oldCredentialId,
            @SerializedName("credential") CredentialView credential) {
    }

    /**
     * Metadata of the replacement credential. Never carries the key or its hash.
     *
     * @param id metadata id of the new credential
     * @param agentId metadata id of the owning agent
     * @param label operator-facing name for this key
     * @param state {@code active} for a replacement
     * @param createdAt ISO-8601 UTC creation instant
     * @param expiresAt optional ISO-8601 UTC expiry instant, carried over from the old credential
     * @param current always true for a replacement: it is the agent's current credential
     */
    record CredentialView(
            @SerializedName("id") String id,
            @SerializedName("agentId") String agentId,
            @SerializedName("label") String label,
            @SerializedName("state") String state,
            @SerializedName("createdAt") String createdAt,
            @SerializedName("expiresAt") String expiresAt,
            @SerializedName("current") boolean current) {
    }
}
