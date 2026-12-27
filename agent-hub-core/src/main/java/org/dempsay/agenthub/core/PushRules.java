package org.dempsay.agenthub.core;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

import org.dempsay.utils.exceptional.api.ExceptionalResponse;
import org.dempsay.utils.exceptional.api.ExceptionalSupplier;

/**
 * Validation helpers for Web Push subscriptions (RFC 8291 / RFC 8292).
 *
 * <p>Endpoint validation enforces HTTPS on the default port (443), rejects IP literals and
 * localhost/local hostnames, and restricts hosts to known browser Web Push services (Google FCM,
 * Mozilla Autopush, Apple Web Push, and Microsoft WNS) to prevent server-side request forgery.
 *
 * @since 1.1.0
 */
public final class PushRules {
    /** Maximum accepted length for a push subscription endpoint URL. */
    public static final int MAX_ENDPOINT_LENGTH = 2048;

    /** Exact decoded byte length of an uncompressed P-256 public key (0x04 || X || Y). */
    public static final int P256DH_BYTE_LENGTH = 65;

    /** Exact decoded byte length of a Web Push authentication secret. */
    public static final int AUTH_BYTE_LENGTH = 16;

    /**
     * Allowlisted browser Web Push service hostnames (exact matches).
     *
     * <ul>
     *   <li>{@code fcm.googleapis.com}: Google FCM (Chrome, Android, Chromium, Brave, Opera, Vivaldi,
     *       non-Windows Edge, modern Samsung Internet)</li>
     *   <li>{@code updates.push.services.mozilla.com}: Mozilla Autopush (Firefox desktop and Android)</li>
     *   <li>{@code web.push.apple.com}: Apple Web Push (Safari on macOS and iOS)</li>
     * </ul>
     */
    private static final List<String> ALLOWED_EXACT_HOSTS = List.of(
            "fcm.googleapis.com",
            "updates.push.services.mozilla.com",
            "web.push.apple.com");

    /**
     * Allowlisted browser Web Push service host suffixes (each requires a non-empty subdomain label).
     *
     * <ul>
     *   <li>{@code .fcm.googleapis.com}: regional/endpoint subdomains under FCM</li>
     *   <li>{@code .push.services.mozilla.com}: Mozilla Autopush service hosts</li>
     *   <li>{@code .push.apple.com}: Apple Web Push service hosts ({@code web.push.apple.com} and regional)</li>
     *   <li>{@code .notify.windows.com}: Microsoft WNS (Edge on Windows, e.g. {@code wns2-*.notify.windows.com})</li>
     * </ul>
     */
    private static final List<String> ALLOWED_HOST_SUFFIXES = List.of(
            ".fcm.googleapis.com",
            ".push.services.mozilla.com",
            ".push.apple.com",
            ".notify.windows.com");

    private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]+={0,2}");
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern IPV4_SHORTHAND_LABEL = Pattern.compile("(?:0x[0-9a-f]+|[0-9]+)");
    private static final ECParameterSpec P256_SPEC = loadP256Spec();

    private PushRules() {
    }

    /**
     * Validates a Web Push subscription endpoint URL. Must be an {@code https} URI on the default
     * port (443) with no embedded user info, must not target localhost, local domains, or IP
     * literals, and must belong to an allowlisted browser push service host.
     *
     * @param endpoint candidate endpoint URL
     * @return problem description, or null when valid
     */
    public static String endpointProblem(final String endpoint) {
        if (Objects.isNull(endpoint) || endpoint.isBlank()) {
            return "endpoint is required";
        }
        final var trimmed = endpoint.trim();
        if (trimmed.length() > MAX_ENDPOINT_LENGTH) {
            return "endpoint is too long";
        }
        final ExceptionalResponse<URI> parsed = ExceptionalSupplier.of(() -> URI.create(trimmed)).execute();
        if (parsed.wasError()) {
            return "endpoint must be a valid https URL";
        }
        final var uri = parsed.response();
        final var scheme = uri.getScheme();
        if (Objects.isNull(scheme) || !"https".equalsIgnoreCase(scheme)) {
            return "endpoint must use the https scheme";
        }
        if (Objects.isNull(uri.getHost()) || uri.getHost().isBlank()) {
            return "endpoint must include a host";
        }
        if (Objects.nonNull(uri.getUserInfo()) || Objects.nonNull(uri.getRawUserInfo())) {
            return "endpoint must not include user info";
        }
        final int port = uri.getPort();
        if (port != -1 && port != 443) {
            return "endpoint must use the default https port";
        }
        final var host = uri.getHost().toLowerCase(Locale.ROOT);
        if (isLocalhostName(host)) {
            return "endpoint must not target localhost or local addresses";
        }
        if (isIpLiteral(host)) {
            return "endpoint must not use an IP address literal";
        }
        if (!isValidDnsHostname(host)) {
            return "endpoint host is invalid";
        }
        if (!isAllowedPushHost(host)) {
            return "endpoint host is not an allowed push service";
        }
        return null;
    }

    /**
     * Returns true when a resolved IP address belongs to a private, loopback, link-local,
     * CGNAT/shared, multicast, unspecified, documentation, or otherwise non-public reserved range
     * that must never be contacted by server-side Web Push delivery.
     *
     * @param address resolved network address
     * @return true when the address must be rejected
     */
    public static boolean isForbiddenAddress(final InetAddress address) {
        if (Objects.isNull(address)) {
            return true;
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        final var bytes = address.getAddress();
        if (bytes.length == 4) {
            return isForbiddenIpv4(bytes, 0);
        }
        if (bytes.length == 16) {
            return isForbiddenIpv6(bytes);
        }
        return true;
    }

    private static boolean isAllowedPushHost(final String host) {
        for (final var exact : ALLOWED_EXACT_HOSTS) {
            if (exact.equals(host)) {
                return true;
            }
        }
        for (final var suffix : ALLOWED_HOST_SUFFIXES) {
            if (host.endsWith(suffix) && host.length() > suffix.length()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLocalhostName(final String host) {
        final var bare = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        return "localhost".equals(bare)
                || bare.endsWith(".localhost")
                || "localhost.localdomain".equals(bare)
                || bare.endsWith(".localhost.localdomain")
                || "ip6-localhost".equals(bare)
                || "ip6-loopback".equals(bare)
                || bare.endsWith(".local")
                || bare.endsWith(".internal");
    }

    private static boolean isIpLiteral(final String host) {
        if (host.startsWith("[") || host.endsWith("]") || host.indexOf(':') >= 0) {
            return true;
        }
        final var parts = host.split("\\.", -1);
        if (parts.length == 0 || parts.length > 4) {
            return false;
        }
        for (final var part : parts) {
            if (part.isEmpty() || !IPV4_SHORTHAND_LABEL.matcher(part).matches()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidDnsHostname(final String host) {
        if (host.isEmpty() || host.length() > 253 || host.startsWith(".") || host.endsWith(".")) {
            return false;
        }
        final var labels = host.split("\\.", -1);
        if (labels.length < 2) {
            return false;
        }
        for (final var label : labels) {
            if (!DNS_LABEL.matcher(label).matches()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isForbiddenIpv4(final byte[] bytes, final int offset) {
        final int b0 = Byte.toUnsignedInt(bytes[offset]);
        final int b1 = Byte.toUnsignedInt(bytes[offset + 1]);
        final int b2 = Byte.toUnsignedInt(bytes[offset + 2]);
        // 0.0.0.0/8 (unspecified/this-network), 10.0.0.0/8 (RFC 1918), 127.0.0.0/8 (loopback)
        if (b0 == 0 || b0 == 10 || b0 == 127) {
            return true;
        }
        // 100.64.0.0/10 (RFC 6598 CGNAT / Tailscale)
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            return true;
        }
        // 169.254.0.0/16 (link-local / cloud metadata), 172.16.0.0/12 (RFC 1918), 192.168.0.0/16 (RFC 1918)
        if (b0 == 169 && b1 == 254 || b0 == 172 && (b1 & 0xF0) == 16 || b0 == 192 && b1 == 168) {
            return true;
        }
        // IETF protocol assignments (192.0.0.0/24), TEST-NET-1/2/3, benchmarking (198.18.0.0/15)
        if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)
                || b0 == 198 && (b1 & 0xFE) == 18
                || b0 == 198 && b1 == 51 && b2 == 100
                || b0 == 203 && b1 == 0 && b2 == 113) {
            return true;
        }
        // 224.0.0.0/4 multicast, 240.0.0.0/4 reserved, 255.255.255.255 broadcast
        return b0 >= 224;
    }

    private static boolean isForbiddenIpv6(final byte[] bytes) {
        final int b0 = Byte.toUnsignedInt(bytes[0]);
        final int b1 = Byte.toUnsignedInt(bytes[1]);
        // Unique Local Addresses fc00::/7, link-local fe80::/10, deprecated site-local fec0::/10, multicast ff00::/8
        if ((b0 & 0xFE) == 0xFC
                || b0 == 0xFE && (b1 & 0xC0) == 0x80
                || b0 == 0xFE && (b1 & 0xC0) == 0xC0
                || b0 == 0xFF) {
            return true;
        }
        // Documentation 2001:db8::/32
        if (b0 == 0x20 && b1 == 0x01
                && Byte.toUnsignedInt(bytes[2]) == 0x0D
                && Byte.toUnsignedInt(bytes[3]) == 0xB8) {
            return true;
        }
        // Discard prefix 100::/64
        if (b0 == 0x01 && bytes[1] == 0 && bytes[2] == 0 && bytes[3] == 0
                && bytes[4] == 0 && bytes[5] == 0 && bytes[6] == 0 && bytes[7] == 0) {
            return true;
        }
        // IPv4-mapped ::ffff:0:0/96 or IPv4-compatible ::/96
        if (hasLeadingZeroBytes(bytes, 10)
                && (bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF
                || bytes[10] == 0 && bytes[11] == 0)) {
            return isForbiddenIpv4(bytes, 12);
        }
        // Well-known NAT64 64:ff9b::/96 (check embedded IPv4) and local-use NAT64 64:ff9b:1::/48
        if (b0 == 0x00 && b1 == 0x64
                && Byte.toUnsignedInt(bytes[2]) == 0xFF
                && Byte.toUnsignedInt(bytes[3]) == 0x9B) {
            if (bytes[4] == 0 && Byte.toUnsignedInt(bytes[5]) == 1) {
                return true;
            }
            if (bytes[4] == 0 && bytes[5] == 0 && bytes[6] == 0 && bytes[7] == 0
                    && bytes[8] == 0 && bytes[9] == 0 && bytes[10] == 0 && bytes[11] == 0) {
                return isForbiddenIpv4(bytes, 12);
            }
        }
        return false;
    }

    private static boolean hasLeadingZeroBytes(final byte[] bytes, final int count) {
        for (int i = 0; i < count; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Validates a base64url-encoded 65-byte uncompressed P-256 public key ({@code p256dh}).
     *
     * @param p256dh candidate key
     * @return problem description, or null when valid
     */
    public static String p256dhProblem(final String p256dh) {
        if (Objects.isNull(p256dh) || p256dh.isBlank()) {
            return "p256dh is required";
        }
        final var trimmed = p256dh.trim();
        if (trimmed.length() > 256 || !BASE64URL.matcher(trimmed).matches()) {
            return "p256dh must be base64url encoded";
        }
        final byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(trimmed);
        } catch (final IllegalArgumentException e) {
            return "p256dh must be valid base64url";
        }
        if (decoded.length != P256DH_BYTE_LENGTH) {
            return "p256dh must decode to " + P256DH_BYTE_LENGTH + " bytes";
        }
        if (decoded[0] != 0x04) {
            return "p256dh must be an uncompressed P-256 public key";
        }
        if (!isOnP256Curve(decoded)) {
            return "p256dh must be a valid P-256 point";
        }
        return null;
    }

    /**
     * Validates a base64url-encoded 16-byte authentication secret ({@code auth}).
     *
     * @param auth candidate auth secret
     * @return problem description, or null when valid
     */
    public static String authProblem(final String auth) {
        if (Objects.isNull(auth) || auth.isBlank()) {
            return "auth is required";
        }
        final var trimmed = auth.trim();
        if (trimmed.length() > 128 || !BASE64URL.matcher(trimmed).matches()) {
            return "auth must be base64url encoded";
        }
        final byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(trimmed);
        } catch (final IllegalArgumentException e) {
            return "auth must be valid base64url";
        }
        if (decoded.length != AUTH_BYTE_LENGTH) {
            return "auth must decode to " + AUTH_BYTE_LENGTH + " bytes";
        }
        return null;
    }

    /**
     * Canonicalizes a valid base64url key to unpadded base64url form.
     *
     * @param base64Url valid base64url string
     * @return unpadded base64url string
     */
    public static String normalizeBase64Url(final String base64Url) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Base64.getUrlDecoder().decode(base64Url.trim()));
    }

    /**
     * Strips path and query from a push endpoint so logs only ever record the push service origin.
     *
     * @param endpoint push subscription endpoint URL
     * @return scheme + host (+ optional port), or {@code "[endpoint]"} when unparseable
     */
    public static String safeEndpointOrigin(final String endpoint) {
        if (Objects.isNull(endpoint) || endpoint.isBlank()) {
            return "[endpoint]";
        }
        final var parsed = ExceptionalSupplier.of(() -> URI.create(endpoint.trim())).execute();
        if (parsed.wasError()) {
            return "[endpoint]";
        }
        final var uri = parsed.response();
        if (Objects.isNull(uri.getScheme()) || Objects.isNull(uri.getHost())) {
            return "[endpoint]";
        }
        final var port = uri.getPort();
        return port > 0
                ? uri.getScheme() + "://" + uri.getHost() + ":" + port
                : uri.getScheme() + "://" + uri.getHost();
    }

    private static boolean isOnP256Curve(final byte[] uncompressed) {
        final var xBytes = new byte[32];
        final var yBytes = new byte[32];
        System.arraycopy(uncompressed, 1, xBytes, 0, 32);
        System.arraycopy(uncompressed, 33, yBytes, 0, 32);
        final var x = new BigInteger(1, xBytes);
        final var y = new BigInteger(1, yBytes);
        final var curve = P256_SPEC.getCurve();
        final var p = ((ECFieldFp) curve.getField()).getP();
        if (x.compareTo(p) >= 0 || y.compareTo(p) >= 0) {
            return false;
        }
        final var lhs = y.multiply(y).mod(p);
        final var rhs = x.pow(3).add(curve.getA().multiply(x)).add(curve.getB()).mod(p);
        return lhs.equals(rhs);
    }

    private static ECParameterSpec loadP256Spec() {
        try {
            final var params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            return params.getParameterSpec(ECParameterSpec.class);
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException("secp256r1 curve parameters are unavailable", e);
        }
    }
}
