package org.dempsay.agenthub.app.http;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;
import org.dempsay.agenthub.app.push.VapidKeys;
import org.dempsay.agenthub.core.PushRules;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.Outcome;
import org.dempsay.agenthub.core.port.PushPreferences;
import org.dempsay.agenthub.core.port.PushPreferencesUpdate;
import org.dempsay.agenthub.store.HubServiceGraph;

/**
 * Authenticated HTTP API routes for Web Push VAPID public key, subscriptions, and preferences.
 *
 * <p>Routes:
 * <ul>
 *   <li>{@code GET /api/v1/push/vapid-public-key}</li>
 *   <li>{@code GET /api/v1/push/subscriptions}</li>
 *   <li>{@code POST /api/v1/push/subscriptions}</li>
 *   <li>{@code DELETE /api/v1/push/subscriptions}</li>
 *   <li>{@code GET /api/v1/push/preferences}</li>
 *   <li>{@code PUT /api/v1/push/preferences}</li>
 * </ul>
 *
 * @since 1.1.0
 */
final class PushRoutes {
    private static final int MAX_BODY_BYTES = 16384;

    private final HttpAdapter http;
    private final HubServiceGraph services;
    private final VapidKeys vapidKeys;

    PushRoutes(final HttpAdapter http, final HubServiceGraph services, final VapidKeys vapidKeys) {
        this.http = http;
        this.services = services;
        this.vapidKeys = vapidKeys;
    }

    void register() {
        http.get("/api/v1/push/vapid-public-key", this::getVapidPublicKey);
        http.get("/api/v1/push/subscriptions", this::listSubscriptions);
        http.post("/api/v1/push/subscriptions", this::upsertSubscription);
        http.delete("/api/v1/push/subscriptions", this::deleteSubscription);
        http.get("/api/v1/push/preferences", this::getPreferences);
        http.put("/api/v1/push/preferences", this::updatePreferences);
    }

    private void getVapidPublicKey(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        sendJson(context, 200, Map.of("publicKey", vapidKeys.publicKeyBase64Url()));
    }

    private void listSubscriptions(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var listed = services.pushSubscriptions().listForAgent(principal.agentId());
        if (listed.wasError()) {
            sendError(context, 500, "INTERNAL_ERROR", "Failed to list push subscriptions");
            return;
        }
        final var body = new LinkedHashMap<String, Object>();
        body.put("subscriptions", listed.response().stream().map(PushRoutes::subscriptionView).toList());
        body.put("defaults", preferencesView(PushPreferences.DEFAULTS));
        sendJson(context, 200, body);
    }

    private void upsertSubscription(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var obj = readJsonObject(context);
        if (obj == null) {
            validationFailed(context, "body", "Request body must be a valid JSON object");
            return;
        }

        final var violations = new ArrayList<ErrorResponse.Violation>();
        final var endpoint = readStringField(obj, "endpoint", violations);

        String p256dh = null;
        String auth = null;
        if (obj.has("keys") && !obj.get("keys").isJsonNull()) {
            if (!obj.get("keys").isJsonObject()) {
                violations.add(new ErrorResponse.Violation("keys", "keys must be an object"));
            } else {
                final var keysObj = obj.getAsJsonObject("keys");
                p256dh = readStringField(keysObj, "p256dh", violations);
                auth = readStringField(keysObj, "auth", violations);
            }
        } else {
            p256dh = readStringField(obj, "p256dh", violations);
            auth = readStringField(obj, "auth", violations);
        }

        PushPreferencesUpdate prefsUpdate = null;
        if (obj.has("preferences") && !obj.get("preferences").isJsonNull()) {
            if (!obj.get("preferences").isJsonObject()) {
                violations.add(new ErrorResponse.Violation("preferences", "preferences must be an object"));
            } else {
                prefsUpdate = readPreferencesUpdate(obj.getAsJsonObject("preferences"), violations);
            }
        }

        if (violations.isEmpty()) {
            final var endpointProblem = PushRules.endpointProblem(endpoint);
            if (endpointProblem != null) {
                violations.add(new ErrorResponse.Violation("endpoint", endpointProblem));
            }
            final var p256dhProblem = PushRules.p256dhProblem(p256dh);
            if (p256dhProblem != null) {
                violations.add(new ErrorResponse.Violation("p256dh", p256dhProblem));
            }
            final var authProblem = PushRules.authProblem(auth);
            if (authProblem != null) {
                violations.add(new ErrorResponse.Violation("auth", authProblem));
            }
        }

        if (!violations.isEmpty()) {
            sendError(context, 422, "VALIDATION_FAILED", "Request validation failed", violations);
            return;
        }

        final var outcome = services.pushSubscriptions().upsert(
                principal.agentId(), endpoint, p256dh, auth, prefsUpdate);
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        final var change = outcome.value();
        sendJson(context, change.created() ? 201 : 200, subscriptionView(change.subscription()));
    }

    private void deleteSubscription(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        var endpoint = queryParam(context, "endpoint");
        if (endpoint == null) {
            final var obj = readJsonObject(context);
            if (obj != null) {
                final var violations = new ArrayList<ErrorResponse.Violation>();
                endpoint = readStringField(obj, "endpoint", violations);
                if (!violations.isEmpty()) {
                    sendError(context, 422, "VALIDATION_FAILED", "Request validation failed", violations);
                    return;
                }
            }
        }
        final var problem = PushRules.endpointProblem(endpoint);
        if (problem != null) {
            validationFailed(context, "endpoint", problem);
            return;
        }
        final var outcome = services.pushSubscriptions().deleteByEndpoint(principal.agentId(), endpoint);
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        sendJson(context, 200, Map.of("deleted", Boolean.TRUE));
    }

    private void getPreferences(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var endpointParam = queryParam(context, "endpoint");
        if (endpointParam != null) {
            final var problem = PushRules.endpointProblem(endpointParam);
            if (problem != null) {
                validationFailed(context, "endpoint", problem);
                return;
            }
        }
        final var listed = services.pushSubscriptions().listForAgent(principal.agentId());
        if (listed.wasError()) {
            sendError(context, 500, "INTERNAL_ERROR", "Failed to load push preferences");
            return;
        }
        final var all = listed.response();
        AetherPersisted<PushSubscriptionDto> selected = null;
        if (endpointParam != null) {
            final var wanted = endpointParam.trim();
            selected = all.stream()
                    .filter(row -> wanted.equals(row.resource().endpoint()))
                    .findFirst()
                    .orElse(null);
        } else if (!all.isEmpty()) {
            selected = all.get(all.size() - 1);
        }

        final var body = new LinkedHashMap<String, Object>();
        body.put("subscribed", Boolean.valueOf(selected != null));
        if (selected != null) {
            body.put("endpoint", selected.resource().endpoint());
            body.put("preferences", preferencesView(PushPreferences.from(selected.resource())));
        } else {
            body.put("preferences", preferencesView(PushPreferences.DEFAULTS));
        }
        body.put("subscriptions", all.stream().map(PushRoutes::subscriptionView).toList());
        sendJson(context, 200, body);
    }

    private void updatePreferences(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var obj = readJsonObject(context);
        if (obj == null) {
            validationFailed(context, "body", "Request body must be a valid JSON object");
            return;
        }

        final var violations = new ArrayList<ErrorResponse.Violation>();
        String endpoint = null;
        if (obj.has("endpoint") && !obj.get("endpoint").isJsonNull()) {
            endpoint = readStringField(obj, "endpoint", violations);
            if (violations.isEmpty() && endpoint != null && !endpoint.isBlank()) {
                final var endpointProblem = PushRules.endpointProblem(endpoint);
                if (endpointProblem != null) {
                    violations.add(new ErrorResponse.Violation("endpoint", endpointProblem));
                }
            }
        }

        final JsonObject prefsSource;
        if (obj.has("preferences") && !obj.get("preferences").isJsonNull()) {
            if (!obj.get("preferences").isJsonObject()) {
                violations.add(new ErrorResponse.Violation("preferences", "preferences must be an object"));
                prefsSource = null;
            } else {
                prefsSource = obj.getAsJsonObject("preferences");
            }
        } else {
            prefsSource = obj;
        }

        final var update = prefsSource == null ? null : readPreferencesUpdate(prefsSource, violations);
        if (violations.isEmpty() && (update == null || !update.hasAny())) {
            violations.add(new ErrorResponse.Violation("preferences",
                    "Provide at least one of mentions, replies, directMessages, channelActivity"));
        }
        if (!violations.isEmpty()) {
            sendError(context, 422, "VALIDATION_FAILED", "Request validation failed", violations);
            return;
        }

        final var outcome = services.pushSubscriptions().updatePreferences(principal.agentId(), endpoint, update);
        if (!outcome.succeeded()) {
            fail(context, outcome);
            return;
        }
        final var updated = outcome.value();
        final var body = new LinkedHashMap<String, Object>();
        body.put("preferences", preferencesView(PushPreferences.from(updated.get(updated.size() - 1).resource())));
        body.put("subscriptions", updated.stream().map(PushRoutes::subscriptionView).toList());
        sendJson(context, 200, body);
    }

    private static Map<String, Object> subscriptionView(final AetherPersisted<PushSubscriptionDto> persisted) {
        final var dto = persisted.resource();
        final var map = new LinkedHashMap<String, Object>();
        map.put("id", persisted.metadata().id());
        map.put("endpoint", dto.endpoint());
        map.put("preferences", preferencesView(PushPreferences.from(dto)));
        map.put("createdAt", persisted.metadata().createdAt().toString());
        map.put("updatedAt", persisted.metadata().updatedAt().toString());
        return map;
    }

    private static Map<String, Object> preferencesView(final PushPreferences prefs) {
        final var map = new LinkedHashMap<String, Object>();
        map.put("mentions", Boolean.valueOf(prefs.mentions()));
        map.put("replies", Boolean.valueOf(prefs.replies()));
        map.put("directMessages", Boolean.valueOf(prefs.directMessages()));
        map.put("channelActivity", Boolean.valueOf(prefs.channelActivity()));
        return map;
    }

    private static PushPreferencesUpdate readPreferencesUpdate(
            final JsonObject source,
            final List<ErrorResponse.Violation> violations) {
        final var mentions = readOptionalBoolean(source, "mentions", violations);
        final var replies = readOptionalBoolean(source, "replies", violations);
        final var directMessages = readOptionalBoolean(source, "directMessages", violations);
        final var channelActivity = readOptionalBoolean(source, "channelActivity", violations);
        return new PushPreferencesUpdate(mentions, replies, directMessages, channelActivity);
    }

    private static Boolean readOptionalBoolean(
            final JsonObject obj,
            final String field,
            final List<ErrorResponse.Violation> violations) {
        if (!obj.has(field) || obj.get(field).isJsonNull()) {
            return null;
        }
        final JsonElement elem = obj.get(field);
        if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isBoolean()) {
            violations.add(new ErrorResponse.Violation(field, field + " must be a boolean"));
            return null;
        }
        return Boolean.valueOf(elem.getAsBoolean());
    }

    private static String readStringField(
            final JsonObject obj,
            final String field,
            final List<ErrorResponse.Violation> violations) {
        if (!obj.has(field) || obj.get(field).isJsonNull()) {
            return null;
        }
        final JsonElement elem = obj.get(field);
        if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
            violations.add(new ErrorResponse.Violation(field, field + " must be a string"));
            return null;
        }
        return elem.getAsString();
    }

    private JsonObject readJsonObject(final HttpAdapter.RequestContext context) {
        final byte[] bytes;
        try {
            bytes = readCapped(context.exchange().getRequestBody(), MAX_BODY_BYTES);
        } catch (final IOException e) {
            return null;
        }
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        final var body = new String(bytes, StandardCharsets.UTF_8);
        if (body.isBlank()) {
            return null;
        }
        try {
            final var parsed = JsonParser.parseString(body);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (final JsonParseException e) {
            return null;
        }
    }

    private static byte[] readCapped(final InputStream in, final int cap) throws IOException {
        final var out = new ByteArrayOutputStream();
        final var buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > cap) {
                return null;
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static String queryParam(final HttpAdapter.RequestContext context, final String name) {
        final var query = context.exchange().getRequestURI().getRawQuery();
        if (query == null) {
            return null;
        }
        for (final var pair : query.split("&")) {
            final var index = pair.indexOf('=');
            if (index > 0 && pair.substring(0, index).equals(name)) {
                final var raw = pair.substring(index + 1);
                try {
                    final var decoded = URLDecoder.decode(raw, StandardCharsets.UTF_8);
                    return decoded.isBlank() ? null : decoded;
                } catch (final IllegalArgumentException e) {
                    return raw.isBlank() ? null : raw;
                }
            }
        }
        return null;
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

    private void fail(final HttpAdapter.RequestContext context, final Outcome<?> outcome) throws IOException {
        switch (outcome.code()) {
            case "NOT_FOUND" -> sendError(context, 404, "NOT_FOUND", outcome.message());
            case "FORBIDDEN" -> sendError(context, 403, "FORBIDDEN", outcome.message());
            case "CONFLICT" -> sendError(context, 409, "CONFLICT", outcome.message());
            case "VALIDATION" -> validationFailed(context, "push", outcome.message());
            default -> sendError(context, 500, "INTERNAL_ERROR", "Internal error processing push request");
        }
    }

    private void sendJson(final HttpAdapter.RequestContext context, final int status, final Object payload)
            throws IOException {
        http.sendSuccess(context, status, http.gson().toJson(payload));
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
        sendJson(context, status, error);
    }
}
