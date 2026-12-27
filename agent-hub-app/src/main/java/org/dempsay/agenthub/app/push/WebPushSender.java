package org.dempsay.agenthub.app.push;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;
import org.dempsay.agenthub.core.PushRules;
import org.dempsay.agenthub.core.port.PushKind;
import org.dempsay.agenthub.core.port.PushSubscriptionPort;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Asynchronous Web Push sender: encrypts generic payloads (RFC 8291), signs VAPID headers
 * (RFC 8292), dispatches off the message-post thread through a bounded work queue (dropping new
 * deliveries with a {@code WARNING} log when saturated), and deletes subscriptions on 404/410.
 *
 * <p>Failures are logged at {@code WARNING} with only the subscription/agent id and push service
 * origin; payload contents, keys, and endpoint paths/query strings are never logged.
 *
 * @since 1.1.0
 */
public final class WebPushSender implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(WebPushSender.class.getName());

    /** Default Time-To-Live header in seconds (24 hours). */
    public static final int DEFAULT_TTL_SECONDS = 86400;

    /** Default Web Push Urgency header value. */
    public static final String DEFAULT_URGENCY = "normal";

    /** Default maximum queued deliveries before excess pushes are dropped. */
    public static final int DEFAULT_QUEUE_CAPACITY = 256;

    private static final int DEFAULT_WORKER_THREADS = 4;

    private final VapidKeys vapidKeys;
    private final WebPushTransport transport;
    private final boolean ownsTransport;
    private final Clock clock;
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile PushSubscriptionPort subscriptions;

    /**
     * Creates a sender backed by JDK {@link HttpWebPushTransport}.
     *
     * @param vapidKeys VAPID key manager
     */
    public WebPushSender(final VapidKeys vapidKeys) {
        this(vapidKeys, new HttpWebPushTransport(), true, Clock.systemUTC(),
                DEFAULT_WORKER_THREADS, DEFAULT_QUEUE_CAPACITY);
    }

    /**
     * Creates a sender with an injected transport and clock (for tests).
     *
     * @param vapidKeys VAPID key manager
     * @param transport outbound transport seam
     * @param clock time source for VAPID JWT {@code exp}
     */
    public WebPushSender(final VapidKeys vapidKeys, final WebPushTransport transport, final Clock clock) {
        this(vapidKeys, transport, false, clock, DEFAULT_WORKER_THREADS, DEFAULT_QUEUE_CAPACITY);
    }

    WebPushSender(
            final VapidKeys vapidKeys,
            final WebPushTransport transport,
            final Clock clock,
            final int workerThreads,
            final int queueCapacity) {
        this(vapidKeys, transport, false, clock, workerThreads, queueCapacity);
    }

    private WebPushSender(
            final VapidKeys vapidKeys,
            final WebPushTransport transport,
            final boolean ownsTransport,
            final Clock clock,
            final int workerThreads,
            final int queueCapacity) {
        if (workerThreads < 1) {
            throw new IllegalArgumentException("workerThreads must be positive");
        }
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("queueCapacity must be positive");
        }
        this.vapidKeys = Objects.requireNonNull(vapidKeys, "vapidKeys");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.ownsTransport = ownsTransport;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.executor = new ThreadPoolExecutor(
                workerThreads,
                workerThreads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                runnable -> {
                    final var thread = new Thread(runnable, "web-push");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Attaches the subscription store so 404/410 push responses delete stale subscriptions.
     *
     * @param subscriptions subscription port
     */
    public void attach(final PushSubscriptionPort subscriptions) {
        this.subscriptions = subscriptions;
    }

    /**
     * Returns the VAPID key manager backing this sender.
     *
     * @return VAPID keys
     */
    public VapidKeys vapidKeys() {
        return vapidKeys;
    }

    /**
     * Queues one encrypted generic push notification asynchronously. Never blocks the caller
     * and never throws.
     *
     * @param subscription target subscription
     * @param kind generic notification kind
     * @param url opaque relative deep-link URL
     */
    public void sendAsync(
            final AetherPersisted<PushSubscriptionDto> subscription,
            final PushKind kind,
            final String url) {
        if (closed.get() || Objects.isNull(subscription) || Objects.isNull(kind)) {
            return;
        }
        try {
            executor.execute(() -> deliver(subscription, kind, url));
        } catch (final RejectedExecutionException rejected) {
            final var reason = closed.get() ? "dispatch rejected" : "queue full; dropping notification";
            LOG.warning("web push agent=" + subscription.resource().agentId()
                    + " sub=" + subscription.metadata().id()
                    + " origin=" + PushRules.safeEndpointOrigin(subscription.resource().endpoint())
                    + " error=" + reason);
        }
    }

    /**
     * Delivers one push synchronously on the calling thread. Used by {@link #sendAsync}
     * and available directly for deterministic tests.
     *
     * @param subscription target subscription
     * @param kind generic notification kind
     * @param url opaque relative deep-link URL
     */
    public void deliver(
            final AetherPersisted<PushSubscriptionDto> subscription,
            final PushKind kind,
            final String url) {
        final var dto = subscription.resource();
        final var subId = subscription.metadata().id();
        final var origin = PushRules.safeEndpointOrigin(dto.endpoint());
        final Exception[] failure = new Exception[1];
        final var sent = ExceptionalSupplier.of(() -> {
            final var endpointUri = URI.create(dto.endpoint());
            final var safeUrl = (url == null || !url.startsWith("/")
                    || url.startsWith("//") || url.contains("\\")) ? "/" : url;
            final var payloadJson = gson.toJson(new PushPayload(kind.wireValue(), safeUrl));
            final var uaPublicKey = Base64.getUrlDecoder().decode(dto.p256dh());
            final var authSecret = Base64.getUrlDecoder().decode(dto.auth());
            final var encrypted = WebPushEncryptor.encrypt(
                    payloadJson.getBytes(StandardCharsets.UTF_8), uaPublicKey, authSecret);
            final var authHeader = vapidKeys.authorizationHeader(endpointUri, clock.instant());

            return Integer.valueOf(transport.send(new WebPushTransport.PushDeliveryRequest(
                    endpointUri, encrypted, authHeader, DEFAULT_TTL_SECONDS, DEFAULT_URGENCY)));
        }).with(error -> failure[0] = error).execute();
        if (sent.wasError()) {
            final var errName = failure[0] == null ? "error" : failure[0].getClass().getSimpleName();
            LOG.warning("web push agent=" + dto.agentId() + " sub=" + subId
                    + " origin=" + origin + " error=" + errName);
            return;
        }
        final int status = sent.response().intValue();
        if (status == 404 || status == 410) {
            LOG.warning("web push agent=" + dto.agentId() + " sub=" + subId
                    + " origin=" + origin + " status=" + status + " action=deleting-subscription");
            final var port = subscriptions;
            if (port != null) {
                port.deleteById(subId);
            }
        } else if (status < 200 || status >= 300) {
            LOG.warning("web push agent=" + dto.agentId() + " sub=" + subId
                    + " origin=" + origin + " status=" + status);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        executor.shutdown();
        var interrupted = false;
        try {
            if (!executor.awaitTermination(1, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (final InterruptedException e) {
            interrupted = true;
            executor.shutdownNow();
        }
        if (ownsTransport && transport instanceof AutoCloseable closeable) {
            ExceptionalSupplier.of(() -> {
                closeable.close();
                return Boolean.TRUE;
            }).execute();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Privacy-preserving wire payload: carries only a generic kind and an opaque relative path.
     * Never contains message text, headlines, sender names, or channel names.
     */
    record PushPayload(String kind, String url) {
    }
}
