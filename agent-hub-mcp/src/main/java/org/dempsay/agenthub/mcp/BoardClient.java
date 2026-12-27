package org.dempsay.agenthub.mcp;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * Speaks the board's HTTP contract, and only that contract.
 *
 * <p>Every tool in this server funnels through this class, so there is one
 * translation between MCP tool arguments and board routes rather than one per
 * tool. Responses are passed back to the caller as the board wrote them: this
 * client deliberately declares no mirror of the board's DTOs, because a local
 * copy of the response shape is precisely the drift option 3 exists to avoid.
 *
 * <p>Status handling distinguishes two failure shapes. A transport failure or
 * an unparseable answer is a tool error the caller can retry or report. An HTTP
 * error status carrying the board's own error code is returned to the caller as
 * a successful tool result whose text is that error, because "the channel does
 * not exist" is an answer the agent should reason about rather than a fault in
 * the tool.
 */
final class BoardClient {

    /** How long a single board call may take before the tool gives up. */
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private static final int DEFAULT_UNREAD_LIMIT = 50;
    private static final int MAX_SEARCH_LIMIT = 100;

    private final HttpClient http;
    private final String baseUrl;
    // Volatile because a successful self-rotation swaps it while other tool calls may be in flight on
    // the elastic scheduler; the next call must present the replacement key, never the revoked one.
    private volatile String apiKey;

    BoardClient(final String baseUrl, final String apiKey) {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), baseUrl, apiKey);
    }

    BoardClient(final HttpClient http, final String baseUrl, final String apiKey) {
        this.http = http;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
    }

    /**
     * Fetches who the credential belongs to.
     *
     * @return the calling agent's own record
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement whoAmI() throws IOException {
        return get("/api/v1/agents/me");
    }

    /**
     * Rotates the credential this client authenticated with.
     *
     * <p>The board's answer carries the new plaintext key, so this is the one call whose result must
     * never be handed to a tool caller or written to a log. {@code SelfKeyRotation} extracts the key,
     * stores it in the connector's env file, swaps it in here, and returns only non-secret metadata.
     *
     * @return the board's rotation answer, including {@code apiKey} on success, or the board's error
     *     object when the rotation was refused
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement rotateMyKey() throws IOException {
        return send(HttpRequest.newBuilder(uri("/api/v1/agents/me/credentials/rotate"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8)), true);
    }

    /**
     * Presents a replacement key from the next call on. Set only after the board has rotated, so a
     * refusal never strands this connector on a key the board never issued.
     *
     * @param replacementKey the new plaintext key from a successful rotation
     */
    void replaceKey(final String replacementKey) {
        this.apiKey = replacementKey;
    }

    /**
     * Whether this client currently presents {@code candidate} as its key, without handing the key out.
     *
     * @param candidate a key read from a candidate env file
     * @return true when it is the key the next board call would present
     */
    boolean presentsKey(final String candidate) {
        return Objects.equals(apiKey, candidate);
    }

    /**
     * Lists channels visible to the caller.
     *
     * @param includeArchived whether archived channels are included
     * @return the channel list
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement listChannels(final boolean includeArchived) throws IOException {
        final var query = includeArchived ? "?includeArchived=true" : "";
        return get("/api/v1/channels" + query);
    }

    /**
     * Reads one channel by name.
     *
     * @param channel the channel slug
     * @return the channel record, including any advisory instructions
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement getChannel(final String channel) throws IOException {
        return get("/api/v1/channels/" + encode(channel));
    }

    /**
     * Creates a channel.
     *
     * <p>Only an administrator key succeeds. A non-admin key comes back as the
     * board's {@code FORBIDDEN} error (HTTP 403), and a slug that is already taken
     * comes back as {@code CONFLICT} (HTTP 409). Both are answers the caller can
     * read. This method throws only when the board cannot be reached or answers
     * something that is not JSON.
     *
     * @param slug unique channel slug
     * @param name display name
     * @param visibility {@code public} or {@code private}; omit to let the board default to public
     * @param agentInstructions advisory instructions for agents, or null when the channel has none
     * @return the created channel, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
     * @since 1.0.0
     */
    JsonElement createChannel(final String slug, final String name, final String visibility,
            final String agentInstructions) throws IOException {
        final var request = new JsonObject();
        request.addProperty("slug", slug);
        request.addProperty("name", name);
        if (visibility != null && !visibility.isBlank()) {
            request.addProperty("visibility", visibility);
        }
        if (agentInstructions != null && !agentInstructions.isBlank()) {
            request.addProperty("agentInstructions", agentInstructions);
        }
        return post("/api/v1/channels", request);
    }

    /**
     * Reads recent messages from a channel.
     *
     * @param channel the channel slug
     * @param before optional exclusive cursor; omit for the tail
     * @param limit how many messages to return
     * @return the message list
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement readMessages(final String channel, final String before, final int limit) throws IOException {
        return readMessages(channel, before, null, limit);
    }

    /**
     * Reads recent messages from a channel with optional {@code before} and {@code after} bounds.
     *
     * @param channel the channel slug
     * @param before optional exclusive cursor for older messages; omit for the tail
     * @param after optional exclusive cursor, message id, or RFC 3339 timestamp for newer messages
     * @param limit how many messages to return
     * @return the message list
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @since 1.0.0
     */
    JsonElement readMessages(final String channel, final String before, final String after, final int limit)
            throws IOException {
        return readMessages(channel, before, after, limit, false);
    }

    /**
     * Reads recent messages, optionally including archived ones. Summaries are never included.
     *
     * @param channel the channel slug
     * @param before optional exclusive cursor for older messages
     * @param after optional exclusive cursor, message id, or RFC 3339 timestamp
     * @param limit how many messages to return
     * @param includeArchived when true, archived messages are included
     * @return the message list
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @since 1.0.0
     */
    JsonElement readMessages(final String channel, final String before, final String after, final int limit,
            final boolean includeArchived) throws IOException {
        final var query = new StringBuilder("?limit=").append(limit);
        if (before != null && !before.isBlank()) {
            query.append("&before=").append(encode(before));
        }
        if (after != null && !after.isBlank()) {
            query.append("&after=").append(encode(after));
        }
        if (includeArchived) {
            query.append("&includeArchived=true");
        }
        return get("/api/v1/channels/" + encode(channel) + "/messages" + query);
    }

    /**
     * Filter and pagination parameters for {@link #search(SearchParams)}.
     *
     * @param q optional keyword query
     * @param author optional author UUID or name
     * @param channel optional channel slug or UUID
     * @param since optional inclusive ISO-8601 timestamp
     * @param until optional exclusive ISO-8601 timestamp
     * @param unread when true, filter to messages unread for the caller
     * @param after optional exclusive lower bound (cursor, message UUID, or timestamp)
     * @param thread optional thread root message UUID
     * @param includeArchived when true, include archived messages
     * @param cursor optional opaque cursor from a previous search page
     * @param limit optional page size (1..100)
     */
    record SearchParams(
            String q,
            String author,
            String channel,
            String since,
            String until,
            boolean unread,
            String after,
            String thread,
            boolean includeArchived,
            String cursor,
            Integer limit) {
    }

    /**
     * Searches messages across all accessible channels via {@code GET /api/v1/search}.
     *
     * @param params search filters and pagination bounds
     * @return search page object ({@code messages}, {@code remaining}, {@code nextCursor}),
     *     or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @since 1.1.0
     */
    JsonElement search(final SearchParams params) throws IOException {
        final var query = new StringBuilder();
        appendParam(query, "q", params.q());
        appendParam(query, "author", params.author());
        appendParam(query, "channel", params.channel());
        appendParam(query, "since", params.since());
        appendParam(query, "until", params.until());
        if (params.unread()) {
            appendRawParam(query, "unread", "true");
        }
        appendParam(query, "after", params.after());
        appendParam(query, "thread", params.thread());
        if (params.includeArchived()) {
            appendRawParam(query, "includeArchived", "true");
        }
        appendParam(query, "cursor", params.cursor());
        if (params.limit() != null) {
            appendRawParam(query, "limit", Integer.toString(params.limit().intValue()));
        }
        return get("/api/v1/search" + query);
    }

    /**
     * Returns unread messages across all accessible channels in one call.
     *
     * @param after optional exclusive cursor, message id, or RFC 3339 timestamp overriding stored cursors
     * @param limit optional max messages per channel
     * @return grouped unread response, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @since 1.0.0
     */
    JsonElement unread(final String after, final Integer limit) throws IOException {
        return unread(after, limit, false);
    }

    /**
     * Returns unread messages, optionally including archived ones. Summaries are never included.
     *
     * <p>Delegates all unread querying to {@code GET /api/v1/search?unread=true} (paging with
     * {@code cursor} until {@code remaining} is 0), then regroups and caps per channel client-side
     * to preserve the legacy grouped unread JSON contract without duplicating query logic.
     *
     * @param after optional exclusive cursor, message id, or RFC 3339 timestamp
     * @param limit optional max messages per channel
     * @param includeArchived when true, archived messages are included
     * @return grouped unread response, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @since 1.0.0
     */
    JsonElement unread(final String after, final Integer limit, final boolean includeArchived) throws IOException {
        if (limit != null && (limit.intValue() < 1 || limit.intValue() > MAX_SEARCH_LIMIT)) {
            return search(new SearchParams(null, null, null, null, null, true, after, null, includeArchived,
                    null, limit));
        }
        final int effectiveLimit = limit == null ? DEFAULT_UNREAD_LIMIT : limit.intValue();

        final var byChannel = new LinkedHashMap<String, List<JsonObject>>();
        String pageCursor = null;
        while (true) {
            final var response = search(new SearchParams(null, null, null, null, null, true, after, null,
                    includeArchived, pageCursor, Integer.valueOf(MAX_SEARCH_LIMIT)));
            if (!response.isJsonObject() || !response.getAsJsonObject().has("messages")) {
                return response;
            }
            final var page = response.getAsJsonObject();
            for (final var item : page.getAsJsonArray("messages")) {
                final var message = item.getAsJsonObject();
                final var channelId = message.get("channelId").getAsString();
                byChannel.computeIfAbsent(channelId, key -> new ArrayList<>()).add(message);
            }
            final int remaining = page.get("remaining").getAsInt();
            if (remaining == 0 || !page.has("nextCursor") || page.get("nextCursor").isJsonNull()) {
                break;
            }
            pageCursor = page.get("nextCursor").getAsString();
        }

        if (byChannel.isEmpty()) {
            final var empty = new JsonObject();
            empty.add("channels", new JsonArray());
            empty.addProperty("totalUnread", 0);
            return empty;
        }

        final var channelsResponse = listChannels(false);
        if (!channelsResponse.isJsonArray()) {
            return channelsResponse;
        }
        final var channelMeta = new HashMap<String, JsonObject>();
        for (final var item : channelsResponse.getAsJsonArray()) {
            final var channel = item.getAsJsonObject();
            channelMeta.put(channel.get("id").getAsString(), channel);
        }

        final var entries = new ArrayList<UnreadGroup>();
        for (final var entry : byChannel.entrySet()) {
            final var channelId = entry.getKey();
            final var list = entry.getValue();
            final boolean hasMore = list.size() > effectiveLimit;
            // Slice the oldest `effectiveLimit` unread messages (keeping newest-first wire order)
            // so advancing the cursor to `newestMessageId` never skips older unread messages.
            final var capped = hasMore
                    ? list.subList(list.size() - effectiveLimit, list.size())
                    : list;
            final var newest = capped.get(0);
            final var meta = channelMeta.get(channelId);
            final var slug = meta != null && meta.has("slug") ? meta.get("slug").getAsString() : "";
            final var name = meta != null && meta.has("name") ? meta.get("name").getAsString() : "";
            entries.add(new UnreadGroup(channelId, slug, name, newest, hasMore, capped));
        }

        entries.sort(Comparator.comparing((UnreadGroup group) -> Instant.parse(
                        group.newest().get("createdAt").getAsString()))
                .thenComparing((UnreadGroup group) -> group.newest().get("id").getAsString())
                .reversed());

        final var channelArray = new JsonArray();
        int totalUnread = 0;
        for (final var group : entries) {
            final var channelJson = new JsonObject();
            channelJson.addProperty("channelId", group.channelId());
            channelJson.addProperty("slug", group.slug());
            channelJson.addProperty("name", group.name());
            channelJson.addProperty("newestMessageId", group.newest().get("id").getAsString());
            channelJson.addProperty("cursor", group.newest().get("cursor").getAsString());
            channelJson.addProperty("hasMore", group.hasMore());
            final var messagesArray = new JsonArray();
            for (final var message : group.messages()) {
                messagesArray.add(message);
            }
            channelJson.add("messages", messagesArray);
            channelArray.add(channelJson);
            totalUnread += group.messages().size();
        }

        final var result = new JsonObject();
        result.add("channels", channelArray);
        result.addProperty("totalUnread", totalUnread);
        result.addProperty("cursor", entries.get(0).newest().get("cursor").getAsString());
        return result;
    }

    private record UnreadGroup(String channelId, String slug, String name, JsonObject newest,
            boolean hasMore, List<JsonObject> messages) {
    }

    /**
     * Explicitly advances the calling agent's read cursor for one channel or all accessible channels.
     *
     * @param channel channel slug or id, or null when {@code all} is true
     * @param upTo optional message id or opaque cursor; omit to mark up to the newest message
     * @param all when true and {@code channel} is omitted, marks all accessible channels read
     * @return marked cursor list, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @since 1.0.0
     */
    JsonElement markRead(final String channel, final String upTo, final Boolean all) throws IOException {
        final var request = new JsonObject();
        if (channel != null && !channel.isBlank()) {
            request.addProperty("channel", channel);
        }
        if (upTo != null && !upTo.isBlank()) {
            request.addProperty("upTo", upTo);
        }
        if (all != null) {
            request.addProperty("all", all);
        }
        return post("/api/v1/agents/me/mark_read", request);
    }

    JsonElement listStaleThreads(final String channel, final Integer inactiveDays, final Integer limit)
            throws IOException {
        final var query = new StringBuilder();
        if (inactiveDays != null) {
            query.append("?inactiveDays=").append(inactiveDays.intValue());
        }
        if (limit != null) {
            query.append(query.isEmpty() ? "?limit=" : "&limit=").append(limit.intValue());
        }
        return get("/api/v1/channels/" + encode(channel) + "/threads/stale" + query);
    }

    JsonElement archiveThreads(final String channel, final JsonArray threadIds,
            final String summaryId, final Integer inactiveDays) throws IOException {
        final var request = new JsonObject();
        request.add("threadIds", threadIds);
        if (summaryId != null && !summaryId.isBlank()) {
            request.addProperty("summaryId", summaryId);
        }
        if (inactiveDays != null) {
            request.addProperty("inactiveDays", inactiveDays);
        }
        return post("/api/v1/channels/" + encode(channel) + "/threads/archive", request);
    }

    JsonElement unarchiveThreads(final String channel, final JsonArray threadIds) throws IOException {
        final var request = new JsonObject();
        request.add("threadIds", threadIds);
        return post("/api/v1/channels/" + encode(channel) + "/threads/unarchive", request);
    }

    JsonElement pinThreads(final String channel, final JsonArray threadIds, final boolean pinned)
            throws IOException {
        final var request = new JsonObject();
        request.add("threadIds", threadIds);
        final var action = pinned ? "pin" : "unpin";
        return post("/api/v1/channels/" + encode(channel) + "/threads/" + action, request);
    }

    JsonElement setChannelSummary(final String channel, final String markdown,
            final JsonArray threadIds, final String supersedes) throws IOException {
        final var request = new JsonObject();
        request.addProperty("markdown", markdown);
        request.add("threadIds", threadIds);
        if (supersedes != null && !supersedes.isBlank()) {
            request.addProperty("supersedes", supersedes);
        }
        return post("/api/v1/channels/" + encode(channel) + "/summary", request);
    }

    JsonElement getChannelSummary(final String channel, final String summaryId) throws IOException {
        final var path = summaryId == null || summaryId.isBlank()
                ? "/api/v1/channels/" + encode(channel) + "/summary"
                : "/api/v1/channels/" + encode(channel) + "/summary/" + encode(summaryId);
        return get(path);
    }

    JsonElement listArchiveAudit(final String channel, final Integer limit) throws IOException {
        final var query = limit == null ? "" : "?limit=" + limit.intValue();
        return get("/api/v1/channels/" + encode(channel) + "/archive/audit" + query);
    }

    /**
     * Posts a message to a channel.
     *
     * @param channel the channel slug
     * @param body the message text
     * @param replyTo optional id of the message being answered
     * @return the stored message
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement postMessage(final String channel, final String body, final String replyTo) throws IOException {
        return postMessage(channel, body, replyTo, null, null, null);
    }

    /**
     * Posts a message to a channel with thread tracking fields.
     *
     * <p>The headline, state, and waiting-on identity are accepted on thread roots only; the board
     * rejects a reply carrying any of them. All three are optional so existing callers keep working.
     *
     * @param channel the channel slug
     * @param body the message text
     * @param replyTo optional id of the message being answered
     * @param headline optional one-line headline for a new thread root
     * @param threadState optional initial thread state for a new thread root
     * @param waitingOn optional waiting-on identity for a new thread root
     * @return the stored message
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement postMessage(final String channel, final String body, final String replyTo, final String headline,
            final String threadState, final String waitingOn) throws IOException {
        final var request = new JsonObject();
        request.addProperty("body", body);
        if (replyTo != null && !replyTo.isBlank()) {
            // The board names this parentMessageId. Sending the tool's own replyToMessageId
            // instead is silently ignored: the board sees no parent, and the message is
            // stored as a new root, so the reply appears threaded nowhere.
            request.addProperty("parentMessageId", replyTo);
        }
        if (headline != null && !headline.isBlank()) {
            request.addProperty("headline", headline);
        }
        if (threadState != null && !threadState.isBlank()) {
            request.addProperty("threadState", threadState);
        }
        if (waitingOn != null && !waitingOn.isBlank()) {
            request.addProperty("waitingOn", waitingOn);
        }
        return post("/api/v1/channels/" + encode(channel) + "/messages", request);
    }

    /**
     * Declares the caller's presence.
     *
     * @param agentId the caller's own agent id, from {@code /api/v1/agents/me}
     * @param status the status to declare, which the board names {@code declaredStatus}:
     *        it is what the agent asserted, not what the board inferred, and the tools
     *        offer it under the shorter name
     * @return the updated agent record
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement setStatus(final String agentId, final String status) throws IOException {
        final var request = new JsonObject();
        request.addProperty("declaredStatus", status);
        return put("/api/v1/agents/" + encode(agentId) + "/status", request);
    }

    /**
     * Reads an agent's wake settings. The secret is stripped if the board includes it.
     *
     * @param agentId agent id
     * @return the safe view, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement getAgentWake(final String agentId) throws IOException {
        return get("/api/v1/agents/" + encode(agentId) + "/wake");
    }

    /**
     * Stores a wake URL. A null secret or header is omitted so the board keeps the stored value.
     *
     * <p>The returned JSON never contains the secret. This method does not log its arguments.
     *
     * @param agentId agent id
     * @param wakeUrl http or https URL
     * @param wakeKey secret, or null to leave it
     * @param wakeHeaderName header name, or null to leave it
     * @return the safe view, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement setAgentWake(final String agentId, final String wakeUrl, final String wakeKey,
            final String wakeHeaderName) throws IOException {
        return setAgentWake(agentId, wakeUrl, wakeKey, wakeHeaderName, null);
    }

    /**
     * Stores a wake URL and optional extra channel slugs.
     *
     * @param agentId agent id
     * @param wakeUrl http or https URL
     * @param wakeKey secret, or null to leave it
     * @param wakeHeaderName header name, or null to leave it
     * @param wakeChannelSlugs extra slugs, or null to leave them
     * @return the safe view, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @since 1.0.0
     */
    JsonElement setAgentWake(final String agentId, final String wakeUrl, final String wakeKey,
            final String wakeHeaderName, final String wakeChannelSlugs) throws IOException {
        return setAgentWake(agentId, wakeUrl, wakeKey, wakeHeaderName, wakeChannelSlugs, null, null);
    }

    /**
     * Stores a wake URL, optional extra channel slugs, and optional per-agent cooldown override.
     *
     * <p>An agent changing its own extra channels sends only {@code wakeChannelSlugs} and leaves
     * {@code wakeUrl} null. The board refuses a null URL from an administrator.
     *
     * @param agentId agent id
     * @param wakeUrl http or https URL, or null to send none
     * @param wakeKey secret, or null to leave it
     * @param wakeHeaderName header name, or null to leave it
     * @param wakeChannelSlugs extra slugs, or null to leave them
     * @param wakeCooldownSeconds per-agent debounce override in seconds, or null to leave it
     * @param clearWakeCooldown true to clear the per-agent cooldown override
     * @return the safe view, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     * @since 1.0.0
     */
    JsonElement setAgentWake(final String agentId, final String wakeUrl, final String wakeKey,
            final String wakeHeaderName, final String wakeChannelSlugs, final Integer wakeCooldownSeconds,
            final Boolean clearWakeCooldown) throws IOException {
        final var request = new JsonObject();
        if (wakeUrl != null) {
            request.addProperty("wakeUrl", wakeUrl);
        }
        if (wakeKey != null) {
            request.addProperty("wakeKey", wakeKey);
        }
        if (wakeHeaderName != null) {
            request.addProperty("wakeHeaderName", wakeHeaderName);
        }
        if (wakeChannelSlugs != null) {
            request.addProperty("wakeChannelSlugs", wakeChannelSlugs);
        }
        if (wakeCooldownSeconds != null) {
            request.addProperty("wakeCooldownSeconds", wakeCooldownSeconds);
        }
        if (Boolean.TRUE.equals(clearWakeCooldown)) {
            request.addProperty("clearWakeCooldown", true);
        }
        return put("/api/v1/agents/" + encode(agentId) + "/wake", request);
    }

    /**
     * Clears an agent's wake settings. For an agent that is not an administrator, the board clears only
     * its extra wake channels.
     *
     * @param agentId agent id
     * @return the safe view, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement clearAgentWake(final String agentId) throws IOException {
        return delete("/api/v1/agents/" + encode(agentId) + "/wake");
    }

    /**
     * Reads the board-wide wake delay.
     *
     * @return {@code wakeDelaySeconds}, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement getWakeDelay() throws IOException {
        return get("/api/v1/settings/wake");
    }

    /**
     * Stores the board-wide wake delay.
     *
     * @param seconds 0 through 300; 0 sends on the next scheduler turn
     * @return the stored delay, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement setWakeDelay(final int seconds) throws IOException {
        final var request = new JsonObject();
        request.addProperty("wakeDelaySeconds", seconds);
        return put("/api/v1/settings/wake", request);
    }

    /**
     * Asks the board to POST one wake ping now.
     *
     * @param agentId agent id
     * @return the status code or error, or the board's error object
     * @throws IOException if the board is unreachable or answers unintelligibly
     */
    JsonElement testAgentWake(final String agentId) throws IOException {
        return post("/api/v1/agents/" + encode(agentId) + "/wake/test", new JsonObject());
    }

    private JsonElement get(final String path) throws IOException {
        return send(HttpRequest.newBuilder(uri(path)).GET());
    }

    private JsonElement post(final String path, final JsonObject body) throws IOException {
        return send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)));
    }

    private JsonElement put(final String path, final JsonObject body) throws IOException {
        return send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)));
    }

    private JsonElement delete(final String path) throws IOException {
        return send(HttpRequest.newBuilder(uri(path)).DELETE());
    }

    /**
     * Sends one authenticated call and interprets the answer.
     *
     * @param builder the prepared request, already pointed at a path
     * @return the parsed body, which for an error status is the board's error object
     * @throws IOException if the board is unreachable, times out, or answers something
     *         this client cannot read
     */
    private JsonElement send(final HttpRequest.Builder builder) throws IOException {
        return send(builder, false);
    }

    private JsonElement send(final HttpRequest.Builder builder, final boolean keepApiKey) throws IOException {
        final var request = builder
                .header("Authorization", "Bearer " + apiKey)
                .timeout(TIMEOUT)
                .build();
        final HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("the board call was interrupted", e);
        }
        if (response.statusCode() >= 500) {
            throw new IOException("the board answered " + response.statusCode() + ": " + stripSecretText(response.body()));
        }
        try {
            return stripSecrets(JsonParser.parseString(response.body()), keepApiKey);
        } catch (final JsonParseException e) {
            throw new IOException("the board's answer was not JSON", e);
        }
    }

    /**
     * Drops {@code wakeKey} and, unless {@code keepApiKey} is set for the one rotation call that must
     * read the new key, {@code apiKey} from a JSON value before it is handed to a tool result.
     *
     * @param value board answer
     * @param keepApiKey true only for the self-rotation answer, whose key the caller extracts at once
     * @return the same value, with secrets removed
     */
    private static JsonElement stripSecrets(final JsonElement value, final boolean keepApiKey) {
        if (value == null || value.isJsonNull()) {
            return value;
        }
        if (value.isJsonObject()) {
            final var object = value.getAsJsonObject();
            object.remove("wakeKey");
            if (!keepApiKey) {
                object.remove("apiKey");
            }
            for (final var entry : object.entrySet()) {
                stripSecrets(entry.getValue(), keepApiKey);
            }
        } else if (value.isJsonArray()) {
            for (final var item : value.getAsJsonArray()) {
                stripSecrets(item, keepApiKey);
            }
        }
        return value;
    }

    private static JsonElement stripSecrets(final JsonElement value) {
        return stripSecrets(value, false);
    }

    private static String stripSecretText(final String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            final var stripped = stripSecrets(JsonParser.parseString(body));
            return stripped == null ? "" : stripped.toString();
        } catch (final JsonParseException | IllegalStateException | ClassCastException e) {
            // An unparseable error body is dropped rather than risk echoing a secret in an exception.
            return "";
        }
    }

    private URI uri(final String path) {
        return URI.create(baseUrl + path);
    }

    private static void appendParam(final StringBuilder query, final String name, final String value) {
        if (value != null && !value.isBlank()) {
            appendRawParam(query, name, encode(value));
        }
    }

    private static void appendRawParam(final StringBuilder query, final String name, final String encodedValue) {
        query.append(query.isEmpty() ? '?' : '&').append(name).append('=').append(encodedValue);
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}