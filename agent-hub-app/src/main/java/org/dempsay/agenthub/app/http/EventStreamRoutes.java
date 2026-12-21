package org.dempsay.agenthub.app.http;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.dempsay.agenthub.app.ChannelWakeups;
import org.dempsay.agenthub.app.SseEventHub;
import org.dempsay.agenthub.app.SseEventHub.AgentEvent;
import org.dempsay.agenthub.app.SseEventHub.ChannelEvent;
import org.dempsay.agenthub.app.SseEventHub.HubEvent;
import org.dempsay.agenthub.app.SseEventHub.MessageEvent;
import org.dempsay.agenthub.app.http.dto.ApiMessageDto;
import org.dempsay.agenthub.core.port.AuthPrincipal;
import org.dempsay.agenthub.core.port.ChannelChange;
import org.dempsay.agenthub.core.service.AfterBound;
import org.dempsay.agenthub.store.HubServiceGraph;
import org.dempsay.utils.exceptional.api.ExceptionalAction;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * {@code GET /api/v1/events}: the Server-Sent Events stream behind the console's live refresh.
 *
 * <p>Two subscription shapes share one route. With no {@code channel} parameter the stream is
 * <b>global</b>: one connection for the whole session carries {@code message} events for every
 * channel the subscriber can read, each identified by the DTO's {@code channelId}. With
 * {@code ?channel=<id-or-slug>} the stream is <b>scoped</b> to that one channel, mirroring the
 * long-poll it replaces. Both shapes stream live:
 *
 * <ul>
 *   <li>{@code message} — {@code {"message": ...}} carrying the full message (and its
 *       {@code channelId}) so the client needs no refetch. On the scoped form the SSE
 *       {@code id:} line is the message cursor; on the global form there is no {@code id:}
 *       line at all, because a single cursor space cannot represent positions in several
 *       channels and a misleading {@code Last-Event-ID} would corrupt reconnect catch-up;</li>
 *   <li>{@code unread} — {@code {"channelId": ..., "newestMessageId": ...}} when a message lands
 *       in any readable channel, a hint the console needs no re-read for (it maintains unread
 *       locally from the accompanying {@code message} event);</li>
 *   <li>{@code agent} — {@code {"agent": ...}} when an agent record changes; administrator
 *       subscribers also receive that agent's credential states as {@code credentials}
 *       ({@code id}/{@code state} only, never a hash or key), so an administrator console can
 *       patch its inventory without a re-read;</li>
 *   <li>{@code channel} — {@code {"channel": ...}} carrying the full channel DTO when a channel
 *       record changes (create, rename, edit, archive, visibility, delete, restore; the DTO's
 *       {@code deleted}/{@code archived} flags are the tombstones), or
 *       {@code {"channelId": ..., "removed": true}} with the id only when this subscriber just
 *       lost the channel from its list — a membership revoke aimed at it, or a switch from
 *       public to private that it can no longer read. Membership hints are narrowed to the
 *       affected agent's streams, and the scoped form carries channel events only for its own
 *       channel.</li>
 * </ul>
 *
 * <p>Catch-up differs by shape. The scoped form subscribes before replaying, replays every
 * message after the client's cursor ({@code after}, or the browser-sent {@code Last-Event-ID}
 * on an automatic reconnect, which wins), then streams live. The global form never replays:
 * there is no cross-channel cursor to replay from, so on reconnect the client performs REST
 * catch-up itself (the channel list, the open channel's {@code messages?after=<cursor>}, and
 * unread counts) and then resumes live events; the console's first connect normally runs no
 * catch-up at all, because it subscribes before its initial snapshot and buffers events until
 * that snapshot lands (see ARCHITECTURE §10b). {@code after}/{@code Last-Event-ID} are ignored
 * on the global form.
 *
 * <p>Idle streams send a comment heartbeat every few seconds so proxies do not reap them, and a
 * subscriber whose bounded queue overflows is dropped: the client reconnects and REST-catches-up
 * (scoped form: server replay), so nothing is lost except a tombstone landing while disconnected
 * or lost to queue overflow. Tombstoning never moves the {@code (createdAt, id)} cursor, so
 * neither scoped replay nor an {@code after}-cursor REST catch-up re-delivers it; the stale body
 * stays on screen until the channel is reloaded with a full latest-page fetch. A slow client
 * cannot grow server memory. Authorization is not a connect-time snapshot: on the scoped form
 * the subscribed channel's access, on the global form the subscriber agent's active lifecycle,
 * and on both forms the state of the credential that authenticated the stream are rechecked on
 * the heartbeat cadence (even while idle, so the long-poll wake suppression the subscription
 * holds is also released), before each replay page, and before every delivered message, agent,
 * or channel event. Delivery is filtered per message by readable channels: a message in a
 * channel the subscriber cannot read is never delivered, not even as an {@code unread} hint.
 * Channel delivery is filtered the same way, with one narrow exception: a subscriber that just
 * lost list visibility — the named member of a revoke, or any subscriber after a public channel
 * turns private — receives an id-only {@code removed} frame instead of the DTO, so its list can
 * drop a channel it demonstrably held a moment ago without learning anything new; a private
 * channel's creation reaches non-members not at all. Losing
 * credential/agency authorization closes the stream; the next connect then answers 401/403 as
 * appropriate. The replay/live dedupe is keyed by message id plus store version, so a tombstone
 * (a new version of a message already sent) is delivered like any other new version instead of
 * being swallowed as a duplicate.
 *
 * <p>Authentication is the normal bearer key, sent as an {@code Authorization: Bearer} header
 * like every other API route. There is no query-parameter key form: the console's vendored
 * sse.js transport can set headers, so no client needs one, and a key in a URL would leak into
 * logs and history.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
final class EventStreamRoutes {
    private static final String CHANNEL = "channel";
    private static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(10);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);
    private static final int REPLAY_PAGE = 100;
    private static final int SENT_IDS_BOUND = 4096;

    private final HttpAdapter http;
    private final HubServiceGraph services;
    private final SseEventHub hub;
    private final ChannelWakeups wakeups;

    EventStreamRoutes(final HttpAdapter http, final HubServiceGraph services, final SseEventHub hub,
            final ChannelWakeups wakeups) {
        this.http = http;
        this.services = services;
        this.hub = hub;
        this.wakeups = wakeups;
    }

    void register() {
        http.get("/api/v1/events", this::streamEvents);
    }

    private void streamEvents(final HttpAdapter.RequestContext context) throws IOException {
        final var principal = authenticate(context);
        if (principal == null) {
            return;
        }
        final var channelParam = param(context, CHANNEL);
        // No channel parameter: the global form (all readable channels, no replay). A channel
        // parameter keeps the scoped form exactly as before, cursor replay included.
        final boolean global = isBlank(channelParam);
        final String channelId;
        final String after;
        if (global) {
            // No connect-time lifecycle check needed here: authenticate() already refuses a
            // non-active agent (401), and stillAuthorized rechecks it for the stream's life.
            channelId = null;
            after = null;
        } else {
            final var channel = resolve(channelParam);
            if (channel == null) {
                notFound(context, "Channel not found");
                return;
            }
            channelId = channel.metadata().id();
            if (!services.channelAccess().canRead(principal.agentId(), channelId)) {
                forbidden(context, "Private channel access denied");
                return;
            }
            after = effectiveAfter(context);
            if (!isBlank(after)) {
                final var parsed = AfterBound.parse(after, id -> services.messages().get(id), channelId);
                if (parsed.wasError()) {
                    validation(context, "after",
                            "after must be a valid cursor, message id in this channel, or ISO-8601 timestamp");
                    return;
                }
            }
        }

        // Subscribe before replaying so nothing posted during the replay is missed; the replay's
        // sent-key set drops the overlap when the queued copy of the same version arrives.
        // No directory/credential snapshot is kept from here on: stillAuthorized rechecks both.
        final var subscription = hub.subscribe();
        final var watches = global ? watchReadableChannels(principal) : List.of(watch(channelId, principal));
        final AutoCloseable watch = () -> {
            for (final var registered : watches) {
                ExceptionalAction.of(registered::close).execute();
            }
        };
        try {
            if (!context.response().claim()) {
                return;
            }
            final var exchange = context.exchange();
            final var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "text/event-stream; charset=utf-8");
            headers.set("Cache-Control", "no-store");
            headers.set("X-Accel-Buffering", "no");
            exchange.sendResponseHeaders(200, 0);
            final var out = exchange.getResponseBody();
            write(out, "retry: 3000\n\n");
            write(out, ": connected\n\n");
            final var sentKeys = new LinkedHashSet<String>();
            // The global form has no replay (no cross-channel cursor exists to replay from);
            // the client REST-catches-up on (re)connect and then resumes live delivery here.
            if (global || replayHistory(out, principal, channelId, after, sentKeys)) {
                streamLive(out, principal, channelId, subscription, sentKeys);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final IOException e) {
            // The client went away mid-stream (or the server is stopping): closing is the whole
            // cleanup, because the subscription is dropped in the finally below.
        } finally {
            ExceptionalAction.of(watch::close).execute();
            subscription.close();
        }
    }

    private void streamLive(final OutputStream out, final AuthPrincipal principal, final String channelId,
            final SseEventHub.Subscription subscription, final Set<String> sentKeys)
            throws IOException, InterruptedException {
        var lastWriteNanos = System.nanoTime();
        var lastAuthCheckNanos = System.nanoTime();
        while (!subscription.overflowed()) {
            final HubEvent event = subscription.poll(POLL_INTERVAL);
            // Recheck on the heartbeat cadence whether or not events are flowing: an idle
            // stream must close (and release its wake watch) when membership, visibility,
            // lifecycle, or the credential goes away, not merely at the next hint.
            if (System.nanoTime() - lastAuthCheckNanos >= HEARTBEAT_INTERVAL.toNanos()) {
                lastAuthCheckNanos = System.nanoTime();
                if (!stillAuthorized(principal, channelId)) {
                    return;
                }
            }
            if (event == null) {
                if (System.nanoTime() - lastWriteNanos >= HEARTBEAT_INTERVAL.toNanos()) {
                    write(out, ": heartbeat\n\n");
                    lastWriteNanos = System.nanoTime();
                }
                continue;
            }
            if (event instanceof MessageEvent message) {
                if (!deliverMessage(out, principal, channelId, message, sentKeys)) {
                    return;
                }
            } else if (event instanceof AgentEvent agent) {
                if (!deliverAgent(out, principal, channelId, agent)) {
                    return;
                }
            } else if (event instanceof ChannelEvent channel) {
                if (!deliverChannel(out, principal, channelId, channel)) {
                    return;
                }
            }
            lastWriteNanos = System.nanoTime();
        }
    }

    /**
     * Delivers one message hint. Returns false when the stream must close: the caller lost read
     * access to the channel it subscribed to (scoped form only), so its next connect (or
     * long-poll) answers 403. A null {@code subscribedChannelId} is the global form: every
     * readable channel's messages are delivered, unreadable channels are skipped silently
     * (never even as an {@code unread} hint), and only credential/agency loss closes the stream
     * (via {@link #stillAuthorized} on the heartbeat cadence and on agent events).
     */
    private boolean deliverMessage(final OutputStream out, final AuthPrincipal principal,
            final String subscribedChannelId, final MessageEvent event, final Set<String> sentKeys)
            throws IOException {
        final var hint = event.message();
        if (!credentialStillActive(principal)) {
            return false;
        }
        if (isBlank(hint.channelId())
                || !services.channelAccess().canRead(principal.agentId(), hint.channelId())) {
            return Objects.isNull(subscribedChannelId) || !subscribedChannelId.equals(hint.channelId());
        }
        final boolean deliverBody = Objects.isNull(subscribedChannelId)
                || subscribedChannelId.equals(hint.channelId());
        if (deliverBody && !isBlank(hint.messageId()) && HttpAdapter.isUuid(hint.messageId())) {
            final var fetched = services.messages().get(UUID.fromString(hint.messageId()));
            if (fetched.wasNoError() && !fetched.response().resource().isSummary()) {
                final var dto = ApiRoutes.toApiMessage(fetched.response());
                if (remember(sentKeys, sentKey(dto, fetched.response().metadata().version()))) {
                    // Global form: no SSE id line (see class Javadoc); scoped form: the cursor.
                    writeEvent(out, "message", Objects.isNull(subscribedChannelId) ? null : dto.cursor(),
                            Map.of("message", dto));
                }
            }
        }
        final var unread = new LinkedHashMap<String, String>();
        unread.put("channelId", hint.channelId());
        unread.put("newestMessageId", hint.messageId());
        writeEvent(out, "unread", null, unread);
        return true;
    }

    /**
     * Delivers one agent hint. Returns false when the stream must close: the subscriber no
     * longer passes the still-authorized recheck, so agent events are never gated on a
     * connect-time directory snapshot.
     */
    private boolean deliverAgent(final OutputStream out, final AuthPrincipal principal,
            final String subscribedChannelId, final AgentEvent event) throws IOException {
        if (!stillAuthorized(principal, subscribedChannelId)) {
            return false;
        }
        if (!services.authorization().canReadAgentDirectory(principal)
                || !HttpAdapter.isUuid(event.agentId())) {
            return true;
        }
        final var found = services.agents().get(UUID.fromString(event.agentId()));
        if (found.wasNoError()) {
            final var payload = new LinkedHashMap<String, Object>();
            payload.put("agent", ApiRoutes.toApiAgent(found.response()));
            // Administrator subscribers also get the agent's credential states (id and state
            // only), so a credential create/revoke/rotate — which publishes this same agent
            // hint — patches the admin inventory live. Non-administrators never receive them:
            // the inventory is administrator-only.
            if (services.authorization().canManageAgents(principal)) {
                payload.put("credentials", credentialStates(event.agentId()));
            }
            writeEvent(out, "agent", null, payload);
        }
        return true;
    }

    /**
     * The credential states the administrator inventory shows for one agent: {@code id} and
     * {@code state} per credential, oldest first, mirroring the inventory endpoint's ordering.
     * Never a hash or a key.
     */
    private List<Map<String, String>> credentialStates(final String agentId) {
        final var listed = services.credentials().list();
        if (listed.wasError()) {
            return List.of();
        }
        return listed.response().stream()
                .filter((final var row) -> agentId.equals(row.resource().agentId()))
                .sorted(Comparator
                        .comparing((final org.dempsay.aether.api.store.AetherPersisted<
                                org.dempsay.agenthub.api.model.AgentCredentialDto> row) -> row.metadata().createdAt())
                        .thenComparing((final org.dempsay.aether.api.store.AetherPersisted<
                                org.dempsay.agenthub.api.model.AgentCredentialDto> row) -> row.metadata().id()))
                .map((final var row) -> Map.of(
                        "id", row.metadata().id(),
                        "state", row.resource().state() == null ? "" : row.resource().state()))
                .toList();
    }

    /**
     * Delivers one channel or membership hint. Returns false when the stream must close: the
     * subscriber no longer passes the still-authorized recheck (on the scoped form that includes
     * losing read access to the subscribed channel, which closes the stream as before).
     *
     * <p>Membership hints ({@code affectedAgentId} set) are delivered only to the affected
     * agent's streams. A subscriber that can still read the channel receives the full DTO
     * (whose {@code deleted}/{@code archived} flags are the tombstones); a subscriber that can
     * no longer read it receives an id-only {@code removed} frame only when it demonstrably held
     * the channel a moment ago — it is the revoked member, or the channel was public immediately
     * before this change. Everyone else receives nothing, so a private channel's creation never
     * leaks to non-members. The scoped form carries channel events only for its own channel.
     */
    private boolean deliverChannel(final OutputStream out, final AuthPrincipal principal,
            final String subscribedChannelId, final ChannelEvent event) throws IOException {
        if (!stillAuthorized(principal, subscribedChannelId)) {
            return false;
        }
        final ChannelChange change = event.change();
        if (change == null || isBlank(change.channelId()) || !HttpAdapter.isUuid(change.channelId())) {
            return true;
        }
        final var subscriberId = principal.agentId().toString();
        if (!isBlank(change.affectedAgentId()) && !change.affectedAgentId().equals(subscriberId)) {
            return true;
        }
        if (Objects.nonNull(subscribedChannelId) && !subscribedChannelId.equals(change.channelId())) {
            return true;
        }
        final var readable = services.channelAccess().canRead(principal.agentId(), change.channelId());
        if (readable) {
            final var found = services.channels().get(UUID.fromString(change.channelId()));
            if (found.wasNoError()) {
                writeEvent(out, "channel", null, Map.of("channel", ApiRoutes.toApiChannel(found.response())));
            }
            return true;
        }
        final var heldItBefore = change.previouslyPublic()
                || subscriberId.equals(change.affectedAgentId());
        if (heldItBefore) {
            final var removed = new LinkedHashMap<String, Object>();
            removed.put("channelId", change.channelId());
            removed.put("removed", Boolean.TRUE);
            writeEvent(out, "channel", null, removed);
        }
        return true;
    }

    /**
     * Replays history after the cursor, rechecking authorization before each page so a long
     * replay does not outlive a revocation that lands mid-replay.
     *
     * @return false when authorization was lost and the stream must close without going live
     */
    private boolean replayHistory(final OutputStream out, final AuthPrincipal principal,
            final String channelId, final String after, final Set<String> sentKeys) throws IOException {
        var cursor = after;
        while (true) {
            if (!stillAuthorized(principal, channelId)) {
                return false;
            }
            final var result = services.messages().list(channelId, REPLAY_PAGE, null, cursor, false);
            if (result.wasError() || result.response().isEmpty()) {
                return true;
            }
            // Pages come back newest-first (the after-page is the oldest slice); send oldest first.
            final var batch = new ArrayList<>(result.response());
            Collections.reverse(batch);
            var lastCursor = cursor;
            for (final var persisted : batch) {
                final ApiMessageDto dto = ApiRoutes.toApiMessage(persisted);
                lastCursor = dto.cursor();
                if (remember(sentKeys, sentKey(dto, persisted.metadata().version()))) {
                    writeEvent(out, "message", dto.cursor(), Map.of("message", dto));
                }
            }
            if (batch.size() < REPLAY_PAGE) {
                return true;
            }
            cursor = lastCursor;
        }
    }

    /**
     * The stream-lifetime recheck. Scoped form: the subscriber must still be able to read the
     * channel it subscribed to (which reloads agent lifecycle, membership, and visibility every
     * call). Global form (null channel): there is no single channel to recheck, so the
     * subscriber agent itself must still be active; per-message delivery still filters by
     * {@code canRead} on the hint's channel. Both forms require the credential that
     * authenticated the stream to still be active for that agent. Authentication itself happens
     * once at connect; this is what stops a revoked or rotated key, a suspended agent, or a lost
     * membership from keeping a long-lived stream fed.
     */
    private boolean stillAuthorized(final AuthPrincipal principal, final String subscribedChannelId) {
        if (Objects.isNull(subscribedChannelId)) {
            return agentStillActive(principal) && credentialStillActive(principal);
        }
        return services.channelAccess().canRead(principal.agentId(), subscribedChannelId)
                && credentialStillActive(principal);
    }

    private boolean agentStillActive(final AuthPrincipal principal) {
        final var found = services.agents().get(principal.agentId());
        return found.wasNoError() && "active".equals(found.response().resource().lifecycleState());
    }

    private AutoCloseable watch(final String channelId, final AuthPrincipal principal) {
        return wakeups.watch(channelId, principal.agentId().toString());
    }

    /**
     * Registers the global subscriber as an active waiter on every channel readable at connect
     * time, so redundant wake pings stay suppressed as with the scoped form. Fails open like
     * {@link ChannelWakeups#watch}: channels that become readable later are simply not watched
     * until the next connect.
     */
    private List<AutoCloseable> watchReadableChannels(final AuthPrincipal principal) {
        final var watches = new ArrayList<AutoCloseable>();
        final var listed = services.channels().listActive();
        if (listed.wasError()) {
            return watches;
        }
        for (final var channel : listed.response()) {
            final var channelId = channel.metadata().id();
            if (services.channelAccess().canRead(principal.agentId(), channelId)) {
                watches.add(watch(channelId, principal));
            }
        }
        return watches;
    }

    private boolean credentialStillActive(final AuthPrincipal principal) {
        final var credentialId = principal.credentialId();
        if (isBlank(credentialId)) {
            // Nothing to recheck against; channel access above already requires an active agent.
            return true;
        }
        if (!HttpAdapter.isUuid(credentialId)) {
            return false;
        }
        final var found = services.credentials().get(UUID.fromString(credentialId));
        if (found.wasError()) {
            return false;
        }
        final var credential = found.response().resource();
        return "active".equals(credential.state())
                && principal.agentId().toString().equals(credential.agentId());
    }

    /**
     * Dedupe key for one sent version of a message. The store mints a fresh version per write,
     * so a tombstone of an already-sent message keys differently from its live version and is
     * delivered; the updated/deleted fields ride along so the key still moves if a store ever
     * reused a version. The message cursor (createdAt, id) is unchanged by tombstoning, which
     * is why an id-only key suppressed the tombstone and replay could never re-send it.
     */
    private static String sentKey(final ApiMessageDto dto, final String version) {
        return dto.id() + "@" + version + "@" + dto.updatedAt() + "@" + dto.deleted() + "@" + dto.removal();
    }

    private static boolean remember(final Set<String> sentKeys, final String sentKey) {
        final var added = sentKeys.add(sentKey);
        while (sentKeys.size() > SENT_IDS_BOUND) {
            final var eldest = sentKeys.iterator();
            eldest.next();
            eldest.remove();
        }
        return added;
    }

    private void writeEvent(final OutputStream out, final String event, final String id, final Object data)
            throws IOException {
        final var frame = new StringBuilder();
        if (Objects.nonNull(id)) {
            frame.append("id: ").append(id).append('\n');
        }
        frame.append("event: ").append(event).append('\n');
        frame.append("data: ").append(http.gson().toJson(data)).append("\n\n");
        write(out, frame.toString());
    }

    private static void write(final OutputStream out, final String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private String effectiveAfter(final HttpAdapter.RequestContext context) {
        final var lastEventId = context.exchange().getRequestHeaders().getFirst("Last-Event-ID");
        if (!isBlank(lastEventId)) {
            // A client's automatic reconnect carries the last message cursor it received; the
            // URL's after is the older snapshot from when the client was constructed.
            return lastEventId.trim();
        }
        return param(context, "after");
    }

    private org.dempsay.aether.api.store.AetherPersisted<org.dempsay.agenthub.api.model.ChannelDto> resolve(
            final String idOrSlug) {
        if (HttpAdapter.isUuid(idOrSlug)) {
            final var byId = services.channels().get(UUID.fromString(idOrSlug));
            return byId.wasError() ? null : byId.response();
        }
        final var bySlug = services.channels().getBySlugAny(idOrSlug);
        return bySlug.wasError() ? null : bySlug.response();
    }

    private AuthPrincipal authenticate(final HttpAdapter.RequestContext context) throws IOException {
        final var header = context.exchange().getRequestHeaders().getFirst("Authorization");
        // Bearer header only, exactly like every other API route: a key in the query
        // string (?key=) is not accepted, in any form.
        if (header == null || !header.startsWith("Bearer ")) {
            sendError(context, 401, "UNAUTHORIZED",
                    "Missing API key: send an Authorization: Bearer header");
            return null;
        }
        final var key = header.substring("Bearer ".length());
        if (isBlank(key)) {
            sendError(context, 401, "UNAUTHORIZED",
                    "Missing API key: send an Authorization: Bearer header");
            return null;
        }
        final var result = services.auth().authenticate(key);
        if (result.wasError()) {
            sendError(context, 401, "UNAUTHORIZED", "Invalid or expired API key");
            return null;
        }
        return result.response();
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

    private static boolean isBlank(final String value) {
        return value == null || value.isBlank();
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

    private void notFound(final HttpAdapter.RequestContext context, final String message) throws IOException {
        sendError(context, 404, "NOT_FOUND", message);
    }

    private void forbidden(final HttpAdapter.RequestContext context, final String message) throws IOException {
        sendError(context, 403, "FORBIDDEN", message);
    }
}
