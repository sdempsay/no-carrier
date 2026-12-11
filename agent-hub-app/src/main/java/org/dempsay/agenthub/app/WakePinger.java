package org.dempsay.agenthub.app;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import org.dempsay.agenthub.core.port.ChannelAccessPort;
import org.dempsay.agenthub.core.port.WakeCredentials;
import org.dempsay.agenthub.core.port.WakeSettingsPort;
import org.dempsay.agenthub.core.port.WakeTrigger;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Sends one HTTP POST per agent, debounced in memory.
 *
 * <p>The first relevant message schedules a ping after the agent's effective debounce
 * delay (its per-agent {@code wakeCooldownSeconds}, or the board-wide
 * {@code wakeDelaySeconds} when unset). Further relevant messages for that agent before
 * the timer fires are merged into the pending batch without adding extra pings, keeping
 * the union of channel slugs, newest message ids, and highest-priority trigger. There is
 * no retry and no message content in the payload. A delay of 0 still runs on the
 * scheduler thread, so the message post never waits on the network.
 *
 * <p>Logs name the agent, sequence number, and the status code or a redacted error.
 * The secret and the URL are removed from anything written here.
 *
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public final class WakePinger implements AutoCloseable {
    static final Logger LOG = Logger.getLogger(WakePinger.class.getName());
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(1);
    private static final Duration CLOSE_FORCE_WAIT = Duration.ofMillis(500);

    private final Gson gson = new GsonBuilder().create();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ScheduledThreadPoolExecutor scheduler = newScheduler();
    private final ConcurrentHashMap<String, PendingWake> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private volatile WakeSettingsPort settings;
    private volatile ChannelAccessPort access;

    private static ScheduledThreadPoolExecutor newScheduler() {
        final var executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            final var thread = new Thread(runnable, "agent-wake");
            thread.setDaemon(true);
            return thread;
        });
        // Queued delayed wakes are discarded on shutdown() instead of being left
        // for the scheduler thread to run at their due time after close().
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return executor;
    }

    /**
     * Supplies settings and the access check. Called once the service graph exists.
     *
     * <p>A debounced wake can fire long after it was scheduled, so each channel in it is checked again
     * against current access at delivery time.
     *
     * @param settings wake settings
     * @param access current channel access
     */
    public void attach(final WakeSettingsPort settings, final ChannelAccessPort access) {
        this.settings = settings;
        this.access = access;
    }

    /**
     * Schedules one empty-body ping for the agent if one is not already waiting.
     *
     * <p>This method does not perform network I/O and does not throw.
     *
     * @param agentId agent id
     */
    public void schedule(final String agentId) {
        schedule(agentId, null, null, null);
    }

    /**
     * Schedules or merges a structured wake ping for the agent.
     *
     * <p>When a ping is already waiting for {@code agentId}, the channel slug, newest message
     * id, and trigger are merged into that waiting ping without scheduling another timer.
     * This method does not perform network I/O and does not throw.
     *
     * @param agentId agent id
     * @param channelSlug slug of the channel with activity, or null for an empty legacy ping
     * @param messageId id of the message that triggered the wake, or null
     * @param trigger reason this agent was matched, or null
     * @since 1.0.0
     */
    public void schedule(final String agentId, final String channelSlug, final String messageId,
            final WakeTrigger trigger) {
        final var current = settings;
        if (Objects.isNull(current) || Objects.isNull(agentId) || agentId.isBlank()) {
            return;
        }
        final var parsedId = ExceptionalSupplier.of(() -> UUID.fromString(agentId)).execute();
        final int delay = Math.max(0, parsedId.wasNoError()
                ? current.effectiveDelaySeconds(parsedId.response())
                : current.delaySeconds());
        final var scheduled = ExceptionalSupplier.of(() -> {
            pending.compute(agentId, (id, existing) -> {
                if (Objects.nonNull(existing) && Objects.nonNull(existing.future) && !existing.future.isDone()) {
                    existing.merge(channelSlug, messageId, trigger);
                    return existing;
                }
                final var batch = new PendingWake();
                batch.merge(channelSlug, messageId, trigger);
                batch.future = scheduler.schedule(() -> fire(id, batch), delay, TimeUnit.SECONDS);
                return batch;
            });
            return Boolean.TRUE;
        }).execute();
        if (scheduled.wasError()) {
            LOG.warning("wake ping agent=" + agentId + " error=schedule rejected");
        }
    }

    /**
     * Sends one marked test ping now and returns the outcome. Used by the administrator test route.
     *
     * <p>The {@code test} marker lets receivers treat a UI test ping as an exception to their
     * normal relevance filtering (always deliver), distinct from structured message wakes and
     * from legacy empty pings. May block for up to about five seconds. Does not log the secret
     * and does not consume a wake sequence number.
     *
     * @param agentId agent id
     * @return status code, a redacted error, or not-configured
     */
    public WakePingResult sendNow(final String agentId) {
        return sendPayload(agentId, "{\"test\":true}");
    }

    /**
     * Cancels and discards any pending debounced wake for {@code agentId}.
     *
     * @param agentId agent id
     * @since 1.0.0
     */
    public void cancel(final String agentId) {
        if (Objects.isNull(agentId) || agentId.isBlank()) {
            return;
        }
        final var removed = pending.remove(agentId);
        if (Objects.nonNull(removed) && Objects.nonNull(removed.future)) {
            removed.future.cancel(false);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // Discard queued wakes without interrupting a ping already running on the
        // scheduler thread. shutdown() drops queued delayed tasks (the scheduler is
        // built with executeExistingDelayedTasksAfterShutdownPolicy=false, so this
        // also covers a wake scheduled just before shutdown whose pending insertion
        // raced past the cancel(false) sweep below); the bounded client shutdown
        // below cancels a stuck exchange.
        scheduler.shutdown();
        pending.values().forEach(wake -> {
            if (Objects.nonNull(wake.future)) {
                wake.future.cancel(false);
            }
        });
        pending.clear();

        var interrupted = false;
        http.shutdown();
        boolean terminated;
        try {
            terminated = http.awaitTermination(CLOSE_GRACE);
        } catch (final InterruptedException e) {
            interrupted = true;
            terminated = false;
        }
        if (!terminated) {
            http.shutdownNow();
            try {
                terminated = http.awaitTermination(CLOSE_FORCE_WAIT);
            } catch (final InterruptedException e) {
                interrupted = true;
            }
        }
        if (!terminated) {
            LOG.warning("wake ping error=http client did not terminate on close");
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void fire(final String agentId, final PendingWake expected) {
        final WakeSnapshot[] claimed = new WakeSnapshot[1];
        pending.computeIfPresent(agentId, (id, current) -> {
            if (current != expected) {
                return current;
            }
            claimed[0] = current.snapshot();
            return null;
        });
        final var taken = claimed[0];
        if (Objects.isNull(taken)) {
            return;
        }
        final var current = settings;
        if (Objects.isNull(current)) {
            return;
        }
        final var parsed = ExceptionalSupplier.of(() -> UUID.fromString(agentId)).execute();
        if (parsed.wasError()) {
            return;
        }
        final UUID id = parsed.response();
        final var credentials = current.credentials(id);
        if (credentials.isEmpty()) {
            return;
        }

        final var snapshot = stillAccessible(id, taken);
        if (taken.hasEvents() && !snapshot.hasEvents()) {
            LOG.info("wake ping agent=" + agentId + " skipped: no channel is accessible any more");
            return;
        }

        final String body;
        final Long seq;
        if (snapshot.hasEvents()) {
            final var allocated = current.nextSeq(id);
            if (allocated.wasError()) {
                LOG.warning("wake ping agent=" + agentId + " error=failed to allocate seq");
                return;
            }
            seq = allocated.response();
            body = gson.toJson(new WakePayload(
                    snapshot.channels(),
                    snapshot.newestMessageIds(),
                    snapshot.trigger().wireValue(),
                    seq.longValue()));
        } else {
            seq = null;
            body = "{}";
        }

        final var result = post(credentials.get(), body);
        final var seqSuffix = Objects.isNull(seq) ? "" : " seq=" + seq;
        if (result.statusCode() != null) {
            LOG.info("wake ping agent=" + agentId + seqSuffix + " status=" + result.statusCode());
        } else if (!result.notConfigured()) {
            LOG.warning("wake ping agent=" + agentId + seqSuffix + " error=" + result.error());
        }
    }

    private WakeSnapshot stillAccessible(final UUID agentId, final WakeSnapshot snapshot) {
        final var check = access;
        final var channels = new ArrayList<String>();
        final var newest = new LinkedHashMap<String, String>();
        for (final var slug : snapshot.channels()) {
            if (Objects.nonNull(check) && check.canBeWoken(agentId, slug)) {
                channels.add(slug);
                newest.put(slug, snapshot.newestMessageIds().get(slug));
            }
        }
        return new WakeSnapshot(List.copyOf(channels), newest, snapshot.trigger());
    }

    private WakePingResult sendPayload(final String agentId, final String body) {
        final var current = settings;
        if (Objects.isNull(current)) {
            return WakePingResult.failed("wake sender is not ready");
        }
        final var parsed = ExceptionalSupplier.of(() -> UUID.fromString(agentId)).execute();
        if (parsed.wasError()) {
            return WakePingResult.unconfigured();
        }
        final UUID id = parsed.response();
        final var credentials = current.credentials(id);
        if (credentials.isEmpty()) {
            return WakePingResult.unconfigured();
        }
        return post(credentials.get(), body);
    }

    private WakePingResult post(final WakeCredentials credentials, final String body) {
        final Exception[] failure = new Exception[1];
        final var sent = ExceptionalSupplier.of(() -> {
            final var builder = HttpRequest.newBuilder(URI.create(credentials.url()))
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (Objects.nonNull(credentials.key()) && !credentials.key().isBlank()) {
                builder.header(credentials.headerName(), credentials.key());
            }
            final var response = http.send(builder.build(), HttpResponse.BodyHandlers.discarding());
            return Integer.valueOf(response.statusCode());
        }).with(error -> failure[0] = error).execute();
        if (sent.wasError()) {
            return WakePingResult.failed(redact(failure[0], credentials));
        }
        return WakePingResult.status(sent.response().intValue());
    }

    /**
     * Removes the secret and the URL from an error message before it is logged or returned.
     *
     * @param error failure from the HTTP client
     * @param credentials material that must not appear in the text
     * @return a short description
     */
    static String redact(final Throwable error, final WakeCredentials credentials) {
        final var detail = new StringBuilder(Objects.isNull(error)
                ? "wake ping failed"
                : error.getClass().getSimpleName());
        final var message = Objects.isNull(error) ? null : error.getMessage();
        if (Objects.nonNull(message) && !message.isBlank()) {
            var cleaned = message;
            if (Objects.nonNull(credentials) && Objects.nonNull(credentials.key()) && !credentials.key().isBlank()) {
                cleaned = cleaned.replace(credentials.key(), "[redacted]");
            }
            if (Objects.nonNull(credentials) && Objects.nonNull(credentials.url()) && !credentials.url().isBlank()) {
                cleaned = cleaned.replace(credentials.url(), "[url]");
            }
            detail.append(": ").append(cleaned);
        }
        return detail.toString();
    }

    /**
     * Outcome of one wake POST.
     *
     * @param statusCode HTTP status from the wake URL, or null when the call did not complete
     * @param error redacted error, or null when a status was received
     * @param notConfigured true when the agent has no wake URL
     */
    public record WakePingResult(Integer statusCode, String error, boolean notConfigured) {
        static WakePingResult status(final int statusCode) {
            return new WakePingResult(statusCode, null, false);
        }

        static WakePingResult failed(final String error) {
            return new WakePingResult(null, error, false);
        }

        static WakePingResult unconfigured() {
            return new WakePingResult(null, null, true);
        }
    }

    /** Mutable batch guarded by {@link ConcurrentHashMap#compute} per agent key. */
    private static final class PendingWake {
        private final LinkedHashMap<String, String> newestByChannel = new LinkedHashMap<>();
        private WakeTrigger trigger;
        private ScheduledFuture<?> future;

        void merge(final String channelSlug, final String messageId, final WakeTrigger incoming) {
            if (Objects.nonNull(channelSlug) && !channelSlug.isBlank()
                    && Objects.nonNull(messageId) && !messageId.isBlank()) {
                newestByChannel.remove(channelSlug);
                newestByChannel.put(channelSlug, messageId);
                trigger = WakeTrigger.higherPriority(trigger, incoming);
            }
        }

        WakeSnapshot snapshot() {
            final var channels = List.copyOf(new ArrayList<>(newestByChannel.keySet()));
            final var ids = new LinkedHashMap<>(newestByChannel);
            return new WakeSnapshot(channels, ids, Objects.isNull(trigger) ? WakeTrigger.CHANNEL_ACTIVITY : trigger);
        }
    }

    private record WakeSnapshot(List<String> channels, Map<String, String> newestMessageIds, WakeTrigger trigger) {
        boolean hasEvents() {
            return !channels.isEmpty();
        }
    }

    private record WakePayload(
            List<String> channels,
            Map<String, String> newestMessageIds,
            String trigger,
            long seq) {
    }
}
