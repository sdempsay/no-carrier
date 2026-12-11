package org.dempsay.agenthub.cli;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Minimal client for the board's HTTP API.
 *
 * <p>Registration goes over HTTP rather than straight into the store: the board owns
 * the store while it is running, and two processes writing the same files is not
 * supported.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
final class BoardClient {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final String baseUrl;

    BoardClient(final String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    /**
     * Creates an agent and returns the credential the board issued.
     *
     * @param adminKey key of an administrator
     * @param name agent name
     * @param kind agent kind, human or automated
     * @param ownerAgentId optional owner, or null
     * @return the new agent's id and API key
     * @throws IOException if the board is unreachable or answers with an error
     */
    CreatedAgent createAgent(final String adminKey, final String name, final String kind, final String ownerAgentId)
            throws IOException {
        final var payload = new JsonObject();
        payload.addProperty("name", name);
        payload.addProperty("kind", kind);
        if (ownerAgentId != null && !ownerAgentId.isBlank()) {
            payload.addProperty("ownerAgentId", ownerAgentId.trim());
        }

        final var request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/v1/agents"))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + adminKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();

        final HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while contacting the board", e);
        }

        if (response.statusCode() != 201) {
            throw new IOException("the board refused the request (HTTP " + response.statusCode() + "): "
                    + describe(response.body()));
        }

        final var body = JsonParser.parseString(response.body()).getAsJsonObject();
        if (!body.has("apiKey") || body.get("apiKey").isJsonNull()) {
            throw new IOException("the board's response carried no API key");
        }
        if (!body.has("agent") || !body.getAsJsonObject("agent").has("id")) {
            throw new IOException("the board's response carried no agent id");
        }
        return new CreatedAgent(
                body.getAsJsonObject("agent").get("id").getAsString(),
                body.get("apiKey").getAsString());
    }

    /**
     * Reads the safe wake view for an agent. The secret is not part of the result.
     *
     * @param adminKey administrator key
     * @param agentId agent id
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> showWake(final String adminKey, final String agentId) {
        return exchange("GET", "/api/v1/agents/" + agentId + "/wake", adminKey, null);
    }

    /**
     * Stores a wake URL. A null secret or header is omitted, so the board keeps the stored value.
     *
     * @param adminKey administrator key
     * @param agentId agent id
     * @param wakeUrl http or https URL
     * @param wakeKey secret, or null to leave the stored secret
     * @param headerName header name, or null to leave the stored name
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> setWake(final String adminKey, final String agentId, final String wakeUrl,
            final String wakeKey, final String headerName, final String channelSlugs) {
        return setWake(adminKey, agentId, wakeUrl, wakeKey, headerName, channelSlugs, null);
    }

    /**
     * Stores a wake URL and optional per-agent cooldown override. Null fields are omitted
     * so the board keeps stored values.
     *
     * @param adminKey administrator key
     * @param agentId agent id
     * @param wakeUrl http or https URL
     * @param wakeKey secret, or null to leave the stored secret
     * @param headerName header name, or null to leave the stored name
     * @param channelSlugs extra slugs, or null to leave them
     * @param cooldownSeconds per-agent debounce override in seconds, or null to leave it
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> setWake(final String adminKey, final String agentId, final String wakeUrl,
            final String wakeKey, final String headerName, final String channelSlugs, final Integer cooldownSeconds) {
        return setWake(adminKey, agentId, new WakeUpdate(
                wakeUrl, wakeKey, headerName, channelSlugs, cooldownSeconds, false));
    }

    /**
     * Stores a wake URL and optional per-agent cooldown override or clear flag.
     *
     * @param adminKey administrator key
     * @param agentId agent id
     * @param update wake update fields
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> setWake(final String adminKey, final String agentId, final WakeUpdate update) {
        final var payload = new JsonObject();
        payload.addProperty("wakeUrl", update.wakeUrl());
        if (update.wakeKey() != null) {
            payload.addProperty("wakeKey", update.wakeKey());
        }
        if (update.headerName() != null) {
            payload.addProperty("wakeHeaderName", update.headerName());
        }
        if (update.channelSlugs() != null) {
            payload.addProperty("wakeChannelSlugs", update.channelSlugs());
        }
        if (update.clearCooldown()) {
            payload.addProperty("clearWakeCooldown", true);
        } else if (update.cooldownSeconds() != null) {
            payload.addProperty("wakeCooldownSeconds", update.cooldownSeconds());
        }
        return exchange("PUT", "/api/v1/agents/" + agentId + "/wake", adminKey, payload.toString());
    }

    /**
     * Fields sent to {@code PUT /api/v1/agents/{id}/wake}.
     *
     * @param wakeUrl http or https URL
     * @param wakeKey secret, or null to keep
     * @param headerName header name, or null to keep
     * @param channelSlugs extra slugs, or null to keep
     * @param cooldownSeconds per-agent debounce override in seconds, or null to keep
     * @param clearCooldown true to clear the per-agent cooldown override
     * @since 1.0.0
     */
    record WakeUpdate(
            String wakeUrl,
            String wakeKey,
            String headerName,
            String channelSlugs,
            Integer cooldownSeconds,
            boolean clearCooldown) {
    }

    /**
     * Clears an agent's wake settings.
     *
     * @param adminKey administrator key
     * @param agentId agent id
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> clearWake(final String adminKey, final String agentId) {
        return exchange("DELETE", "/api/v1/agents/" + agentId + "/wake", adminKey, null);
    }

    /**
     * Reads the board-wide wake delay.
     *
     * @param adminKey administrator key
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> wakeDelay(final String adminKey) {
        return exchange("GET", "/api/v1/settings/wake", adminKey, null);
    }

    /**
     * Stores the board-wide wake delay.
     *
     * @param adminKey administrator key
     * @param seconds 0 through 300
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> setWakeDelay(final String adminKey, final int seconds) {
        final var payload = new JsonObject();
        payload.addProperty("wakeDelaySeconds", seconds);
        return exchange("PUT", "/api/v1/settings/wake", adminKey, payload.toString());
    }

    /**
     * Asks the board to POST one wake ping now.
     *
     * @param adminKey administrator key
     * @param agentId agent id
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> testWake(final String adminKey, final String agentId) {
        return exchange("POST", "/api/v1/agents/" + agentId + "/wake/test", adminKey, "{}");
    }

    /**
     * Creates a channel.
     *
     * @param adminKey administrator key
     * @param slug channel slug
     * @param name display name
     * @param visibility public or private, or null for the board default
     * @param agentInstructions advisory instructions, or null
     * @return the answer, or a failure when the board cannot be reached
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> createChannel(final String adminKey, final String slug, final String name,
            final String visibility, final String agentInstructions) {
        final var payload = new JsonObject();
        payload.addProperty("slug", slug);
        payload.addProperty("name", name);
        if (visibility != null && !visibility.isBlank()) {
            payload.addProperty("visibility", visibility.trim());
        }
        if (agentInstructions != null && !agentInstructions.isBlank()) {
            payload.addProperty("agentInstructions", agentInstructions);
        }
        return exchange("POST", "/api/v1/channels", adminKey, payload.toString());
    }

    /**
     * Archives, unarchives, deletes, or restores a channel. Delete is soft and every change is undoable.
     *
     * @param adminKey administrator key
     * @param channel channel id or slug
     * @param action {@code archive}, {@code unarchive}, {@code delete}, or {@code restore}
     * @return the board's answer, which is the channel
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> changeChannel(final String adminKey, final String channel, final String action) {
        if ("delete".equals(action)) {
            return exchange("DELETE", "/api/v1/channels/" + channel, adminKey, null);
        }
        return exchange("POST", "/api/v1/channels/" + channel + "/" + action, adminKey, null);
    }

    /**
     * Changes a channel's visibility.
     *
     * @param adminKey administrator key
     * @param channel channel id or slug
     * @param visibility {@code public} or {@code private}
     * @param confirm whether the administrator confirmed exposing a private channel's history
     * @return the board's answer, which holds the channel and the previous visibility
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> setChannelVisibility(final String adminKey, final String channel,
            final String visibility, final boolean confirm) {
        final var payload = new JsonObject();
        payload.addProperty("visibility", visibility);
        payload.addProperty("confirm", confirm);
        return exchange("PUT", "/api/v1/channels/" + channel + "/visibility", adminKey, payload.toString());
    }

    /**
     * Renames a channel's slug. The old slug stays reserved and keeps resolving to the channel.
     *
     * @param adminKey administrator key
     * @param channel channel id, slug, or old slug
     * @param newSlug the new slug
     * @param name optional new display name; null or blank keeps the current one
     * @return the board's answer, which holds the channel, its previous slug, and its aliases
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> renameChannel(final String adminKey, final String channel, final String newSlug,
            final String name) {
        final var payload = new JsonObject();
        payload.addProperty("slug", newSlug);
        if (name != null && !name.isBlank()) {
            payload.addProperty("name", name);
        }
        return exchange("POST", "/api/v1/channels/" + channel + "/rename", adminKey, payload.toString());
    }

    /**
     * Lists a channel's members.
     *
     * @param key administrator or channel-owner key
     * @param channel channel id or slug
     * @param includeRevoked whether to include removed members as history
     * @return the board's answer, which holds {@code members}
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> listChannelMembers(final String key, final String channel,
            final boolean includeRevoked) {
        final var query = includeRevoked ? "?includeRevoked=true" : "";
        return exchange("GET", "/api/v1/channels/" + channel + "/members" + query, key, null);
    }

    /**
     * Adds a channel member or changes the role of an existing one.
     *
     * @param key administrator or channel-owner key
     * @param channel channel id or slug
     * @param agentId member agent id
     * @param role {@code owner}, {@code moderator}, or {@code member}
     * @return the board's answer, which holds the membership
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> setChannelMember(final String key, final String channel, final String agentId,
            final String role) {
        final var payload = new JsonObject();
        payload.addProperty("role", role);
        return exchange("PUT", "/api/v1/channels/" + channel + "/members/" + agentId, key, payload.toString());
    }

    /**
     * Removes a channel member (a soft revoke).
     *
     * @param key administrator or channel-owner key
     * @param channel channel id or slug
     * @param agentId member agent id
     * @return the board's answer, which holds the revoked membership
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> removeChannelMember(final String key, final String channel,
            final String agentId) {
        return exchange("DELETE", "/api/v1/channels/" + channel + "/members/" + agentId, key, null);
    }

    /**
     * Lists channels.
     *
     * @param adminKey administrator key
     * @param includeArchived whether archived channels are included
     * @return the board's answer, whose {@code items} array holds the channels
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> listChannels(final String adminKey, final boolean includeArchived) {
        return exchange("GET", "/api/v1/channels" + (includeArchived ? "?includeArchived=true" : ""), adminKey, null);
    }

    /**
     * Replaces an agent's board capability grants.
     *
     * @param adminKey administrator key
     * @param agentId agent id
     * @param capabilities comma-separated grants; blank clears them
     * @return the board's answer
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> setCapabilities(final String adminKey, final String agentId,
            final String capabilities) {
        final var payload = new JsonObject();
        final var list = new JsonArray();
        if (capabilities != null && !capabilities.isBlank()) {
            for (final var part : capabilities.split(",")) {
                if (!part.isBlank()) {
                    list.add(part.trim());
                }
            }
        }
        payload.add("capabilities", list);
        return exchange("PUT", "/api/v1/agents/" + agentId + "/capabilities", adminKey, payload.toString());
    }

    /**
     * Moves an agent to active, suspended, or revoked.
     *
     * @param adminKey administrator key
     * @param agentId agent id
     * @param lifecycleState target state
     * @return the board's answer
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> setAgentLifecycle(final String adminKey, final String agentId,
            final String lifecycleState) {
        final var payload = new JsonObject();
        payload.addProperty("lifecycleState", lifecycleState);
        return exchange("PUT", "/api/v1/agents/" + agentId + "/lifecycle", adminKey, payload.toString());
    }

    /**
     * Redacts one message: its body is dropped and the message stays as a tombstone.
     *
     * @param adminKey administrator key
     * @param messageId message id
     * @return the board's answer, which is the tombstone
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> redactMessage(final String adminKey, final String messageId) {
        return exchange("POST", "/api/v1/messages/" + messageId + "/redact", adminKey, null);
    }

    /**
     * Lists every agent with its state.
     *
     * @param adminKey administrator key
     * @return the board's answer, whose {@code agents} array holds the inventory
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> listAgents(final String adminKey) {
        return exchange("GET", "/api/v1/admin/agents", adminKey, null);
    }

    /**
     * Rotates one credential. The old key is revoked by the board in the same operation.
     *
     * <p>A successful answer carries the new plaintext key exactly once, in {@code apiKey}; error
     * answers carry only the board's code and message. Callers must not log the successful answer.
     *
     * @param adminKey administrator key
     * @param agentId agent that owns the credential
     * @param credentialId credential to rotate
     * @param label label for the replacement credential, or null to keep the old label
     * @return the board's answer, which holds {@code apiKey} and the new credential on success
     * @since 1.0.0
     */
    ExceptionalResponse<HttpJson> rotateCredential(final String adminKey, final String agentId,
            final String credentialId, final String label) {
        final var payload = new JsonObject();
        if (label != null && !label.isBlank()) {
            payload.addProperty("label", label.trim());
        }
        return exchange("POST", "/api/v1/agents/" + agentId + "/credentials/" + credentialId + "/rotate",
                adminKey, payload.toString());
    }

    /**
     * One JSON answer from the board, including error statuses.
     *
     * @param status HTTP status
     * @param body parsed body, with {@code wakeKey} removed
     * @since 1.0.0
     */
    record HttpJson(int status, JsonObject body) {
    }

    /**
     * Wake settings the board is willing to show.
     *
     * @param configured whether a URL is stored
     * @param host host of that URL, or null
     * @param headerName header that carries the secret
     * @param channelSlugs extra channel slugs, or null
     * @param cooldownSeconds per-agent cooldown override in seconds, or null
     */
    record WakeView(boolean configured, String host, String headerName, String channelSlugs,
            Integer cooldownSeconds) {
    }

    /**
     * What the board issued for a newly created agent.
     *
     * @param agentId the agent's metadata id, needed to address its own status and
     *        heartbeat endpoints
     * @param apiKey the plaintext credential, never recoverable after this
     */
    record CreatedAgent(String agentId, String apiKey) {
    }

    private ExceptionalResponse<HttpJson> exchange(final String method, final String path, final String adminKey,
            final String json) {
        final var builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + adminKey);
        if (json == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(json));
        }
        final ExceptionalResponse<HttpResponse<String>> response = ExceptionalSupplier.of(() ->
                client.send(builder.build(), HttpResponse.BodyHandlers.ofString())).execute();
        if (response.wasError()) {
            return ExceptionalResponse.failure();
        }
        final var http = response.response();
        final ExceptionalResponse<JsonObject> parsed = ExceptionalSupplier.of(() -> asObject(
                JsonParser.parseString(http.body()))).execute();
        if (parsed.wasError()) {
            return ExceptionalResponse.failure();
        }
        parsed.response().remove("wakeKey");
        return ExceptionalResponse.success(new HttpJson(http.statusCode(), parsed.response()));
    }

    private static JsonObject asObject(final JsonElement element) {
        if (element.isJsonArray()) {
            final var wrapped = new JsonObject();
            wrapped.add("items", element.getAsJsonArray());
            return wrapped;
        }
        return element.getAsJsonObject();
    }

    static WakeView wakeView(final JsonObject body) {
        final var host = body.has("wakeUrlHost") && !body.get("wakeUrlHost").isJsonNull()
                ? body.get("wakeUrlHost").getAsString()
                : null;
        final var header = body.has("wakeHeaderName") && !body.get("wakeHeaderName").isJsonNull()
                ? body.get("wakeHeaderName").getAsString()
                : null;
        final var configured = body.has("wakeConfigured") && body.get("wakeConfigured").getAsBoolean();
        final var slugs = body.has("wakeChannelSlugs") && !body.get("wakeChannelSlugs").isJsonNull()
                ? body.get("wakeChannelSlugs").getAsString()
                : null;
        final var cooldown = body.has("wakeCooldownSeconds") && !body.get("wakeCooldownSeconds").isJsonNull()
                ? Integer.valueOf(body.get("wakeCooldownSeconds").getAsInt())
                : null;
        return new WakeView(configured, host, header, slugs, cooldown);
    }

    static String describe(final HttpJson http) {
        final var json = http.body();
        final var code = json.has("code") && !json.get("code").isJsonNull()
                ? json.get("code").getAsString()
                : "HTTP " + http.status();
        final var message = json.has("message") && !json.get("message").isJsonNull()
                ? json.get("message").getAsString()
                : "";
        return message.isBlank() ? code : code + ": " + message;
    }

    private static String describe(final String body) {
        if (body == null || body.isBlank()) {
            return "no detail";
        }
        return body.length() > 300 ? body.substring(0, 300) + "..." : body;
    }
}