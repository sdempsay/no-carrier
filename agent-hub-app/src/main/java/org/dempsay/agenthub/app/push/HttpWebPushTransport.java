package org.dempsay.agenthub.app.push;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.logging.Logger;

import org.dempsay.agenthub.core.PushRules;

/**
 * JDK {@link HttpClient}-backed {@link WebPushTransport}.
 *
 * <p>Re-validates endpoints against {@link PushRules#endpointProblem(String)} and rejects any host
 * whose DNS resolution yields a private, loopback, link-local, or reserved IP address before
 * issuing an outbound POST.
 *
 * @since 1.1.0
 */
public final class HttpWebPushTransport implements WebPushTransport, AutoCloseable {
    private static final Logger LOG = Logger.getLogger(HttpWebPushTransport.class.getName());
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(1);
    private static final Duration CLOSE_FORCE_WAIT = Duration.ofMillis(500);

    @FunctionalInterface
    interface AddressResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final AddressResolver resolver;

    /**
     * Creates a transport using the platform DNS resolver.
     */
    public HttpWebPushTransport() {
        this(InetAddress::getAllByName);
    }

    HttpWebPushTransport(final AddressResolver resolver) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
    }

    @Override
    public int send(final PushDeliveryRequest request) throws Exception {
        validateDeliveryTarget(request.endpoint(), resolver);
        final var httpRequest = HttpRequest.newBuilder(request.endpoint())
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/octet-stream")
                .header("Content-Encoding", "aes128gcm")
                .header("TTL", Integer.toString(request.ttlSeconds()))
                .header("Urgency", request.urgency())
                .header("Authorization", request.authorizationHeader())
                .POST(HttpRequest.BodyPublishers.ofByteArray(request.encryptedBody()))
                .build();
        final var response = http.send(httpRequest, HttpResponse.BodyHandlers.discarding());
        return response.statusCode();
    }

    static void validateDeliveryTarget(final URI endpoint, final AddressResolver resolver)
            throws UnknownHostException {
        if (Objects.isNull(endpoint)) {
            throw new IllegalArgumentException("endpoint is required");
        }
        final var problem = PushRules.endpointProblem(endpoint.toString());
        if (problem != null) {
            throw new IllegalArgumentException("Rejected push endpoint: " + problem);
        }
        final var resolved = resolver.resolve(endpoint.getHost());
        if (resolved == null || resolved.length == 0) {
            throw new UnknownHostException("Push endpoint host resolved to no addresses");
        }
        for (final var addr : resolved) {
            if (PushRules.isForbiddenAddress(addr)) {
                throw new IllegalArgumentException("Rejected push endpoint resolving to non-public address");
            }
        }
    }

    @Override
    public void close() {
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
            LOG.warning("web push http client did not terminate on close");
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
