package org.dempsay.agenthub.app.push;

import java.net.URI;

/**
 * Outbound transport seam for delivering one encrypted RFC 8291 Web Push HTTP request.
 *
 * <p>Production uses {@link HttpWebPushTransport} backed by {@link java.net.http.HttpClient};
 * tests can supply a fake transport to inspect headers, decrypt payloads, and simulate
 * 404/410 subscription expiry without network calls.
 *
 * @since 1.1.0
 */
@FunctionalInterface
public interface WebPushTransport {

    /**
     * One encrypted Web Push delivery ready for HTTP POST.
     *
     * @param endpoint push service HTTPS endpoint URI
     * @param encryptedBody RFC 8291 {@code aes128gcm} encrypted payload bytes
     * @param authorizationHeader RFC 8292 {@code vapid t=..., k=...} header value
     * @param ttlSeconds {@code TTL} header value in seconds
     * @param urgency {@code Urgency} header value (for example {@code normal})
     */
    record PushDeliveryRequest(
            URI endpoint,
            byte[] encryptedBody,
            String authorizationHeader,
            int ttlSeconds,
            String urgency) {
    }

    /**
     * Delivers one encrypted Web Push request and returns the push service's HTTP status code.
     *
     * @param request encrypted push delivery request
     * @return HTTP status code returned by the push service
     * @throws Exception on network or transport failure
     */
    int send(PushDeliveryRequest request) throws Exception;
}
