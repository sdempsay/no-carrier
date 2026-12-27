package org.dempsay.agenthub.app.push;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;

/**
 * VAPID (RFC 8292) ES256 keypair management and JWT signing using JDK JCA only.
 *
 * <p>Generates an ES256 ({@code secp256r1}) keypair lazily on first use. When backed by a
 * persistent data directory, persists the keypair to {@code vapid-keys.json} with mode
 * {@code 0600} where the filesystem supports POSIX permissions. On load, verifies that the
 * persisted public key cryptographically matches the private key and fails loudly with a
 * {@code SEVERE} log and {@link IllegalStateException} if mismatched (rather than silently
 * regenerating and invalidating active subscriptions or sending with broken keys). The private
 * key is never logged and is excluded from {@link #toString()}.
 *
 * @since 1.1.0
 */
public final class VapidKeys {
    private static final Logger LOG = Logger.getLogger(VapidKeys.class.getName());

    /**
     * Environment variable allowing operators to configure the RFC 8292 {@code sub} claim
     * ({@code mailto:} or {@code https:} URI identifying the push application server operator).
     */
    public static final String SUBJECT_ENV = "AGENT_HUB_VAPID_SUBJECT";

    /**
     * Default RFC 8292 {@code sub} placeholder constant used when no operator subject is configured.
     * Override via {@value #SUBJECT_ENV} in deployments that publish a custom contact URI.
     */
    public static final String DEFAULT_SUBJECT = "https://github.com/sdempsay/no-carrier";

    /** File name inside the persistent data directory storing the generated VAPID keypair. */
    public static final String KEY_FILE_NAME = "vapid-keys.json";

    /** Default VAPID JWT lifetime (12 hours, well within RFC 8292's 24-hour maximum). */
    public static final long TOKEN_LIFETIME_SECONDS = 12L * 60L * 60L;

    private static final String JWT_HEADER_JSON = "{\"typ\":\"JWT\",\"alg\":\"ES256\"}";
    private static final String JWT_HEADER_B64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(JWT_HEADER_JSON.getBytes(StandardCharsets.UTF_8));
    private static final byte[] KEYPAIR_CHECK_PROBE = "no-carrier-vapid-keypair-check"
            .getBytes(StandardCharsets.US_ASCII);
    private static final Set<PosixFilePermission> OWNER_READ_WRITE = PosixFilePermissions.fromString("rw-------");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final Path keyFile;
    private final String subject;
    private final Object lock = new Object();
    private volatile KeyMaterial cached;

    /**
     * Creates a VAPID key manager backed by the given data directory (or in-memory when null).
     *
     * @param dataDir persistent data directory, or null for ephemeral in-memory keys
     * @param subject RFC 8292 {@code sub} URI, or null/blank to fall back to {@link #DEFAULT_SUBJECT}
     */
    public VapidKeys(final Path dataDir, final String subject) {
        this.keyFile = dataDir == null ? null : dataDir.resolve(KEY_FILE_NAME);
        this.subject = resolveSubject(subject);
    }

    /**
     * Creates a VAPID key manager with a pre-supplied keypair (for deterministic tests).
     *
     * @param keyPair ES256 keypair
     * @param subject RFC 8292 {@code sub} URI, or null/blank for {@link #DEFAULT_SUBJECT}
     * @return VAPID key manager using the supplied keypair
     */
    public static VapidKeys fromKeyPair(final KeyPair keyPair, final String subject) {
        final var keys = new VapidKeys(null, subject);
        final var pub = (ECPublicKey) keyPair.getPublic();
        final var priv = (ECPrivateKey) keyPair.getPrivate();
        if (!keyPairMatches(pub, priv)) {
            throw new IllegalArgumentException("VAPID public key does not match private key");
        }
        final var pubB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(WebPushEncryptor.encodeUncompressedPublicKey(pub));
        keys.cached = new KeyMaterial(pub, priv, pubB64);
        return keys;
    }

    /**
     * Resolves the VAPID subject from config, environment, or {@link #DEFAULT_SUBJECT}.
     *
     * @param configured explicit subject, or null
     * @return validated {@code mailto:} or {@code https:} subject URI
     */
    public static String resolveSubject(final String configured) {
        final var raw = (configured != null && !configured.isBlank())
                ? configured.trim()
                : System.getenv(SUBJECT_ENV);
        if (raw != null && !raw.isBlank()) {
            final var candidate = raw.trim();
            if (isValidSubject(candidate)) {
                return candidate;
            }
            LOG.warning("Ignoring invalid VAPID subject configuration; falling back to default subject");
        }
        return DEFAULT_SUBJECT;
    }

    /**
     * Returns the configured RFC 8292 {@code sub} claim.
     *
     * @return subject URI
     */
    public String subject() {
        return subject;
    }

    /**
     * Returns the base64url-encoded 65-byte uncompressed P-256 public key for clients to pass
     * as {@code applicationServerKey} to {@code PushManager.subscribe()}.
     *
     * @return unpadded base64url VAPID public key
     */
    public String publicKeyBase64Url() {
        return material().publicKeyBase64Url();
    }

    /**
     * Returns the active VAPID EC public key.
     *
     * @return P-256 public key
     */
    public ECPublicKey publicKey() {
        return material().publicKey();
    }

    /**
     * Builds the RFC 8292 {@code Authorization} header value ({@code vapid t=<jwt>, k=<pubkey>})
     * for the given push subscription endpoint.
     *
     * @param endpoint push subscription endpoint URI
     * @param now current instant
     * @return Authorization header value
     */
    public String authorizationHeader(final URI endpoint, final Instant now) {
        final var mat = material();
        final var audience = audienceOf(endpoint);
        final var jwt = signJwt(mat.privateKey(), audience, subject, now);
        return "vapid t=" + jwt + ", k=" + mat.publicKeyBase64Url();
    }

    /**
     * Creates a signed RFC 8292 ES256 JWT for the given audience origin and timestamp.
     *
     * @param audience push service origin (e.g. {@code https://fcm.googleapis.com})
     * @param now current instant
     * @return compact JWS ({@code header.payload.signature})
     */
    public String createJwt(final String audience, final Instant now) {
        return signJwt(material().privateKey(), audience, subject, now);
    }

    /**
     * Verifies an ES256 VAPID JWT signature against an EC public key.
     *
     * @param jwt compact JWS string
     * @param publicKey VAPID EC public key
     * @return true when the signature is valid
     */
    public static boolean verifyJwtSignature(final String jwt, final ECPublicKey publicKey) {
        if (Objects.isNull(jwt) || Objects.isNull(publicKey)) {
            return false;
        }
        final var parts = jwt.split("\\.", -1);
        if (parts.length != 3) {
            return false;
        }
        try {
            final var signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
            final var sigBytes = Base64.getUrlDecoder().decode(parts[2]);
            if (sigBytes.length != 64) {
                return false;
            }
            final var verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
            verifier.initVerify(publicKey);
            verifier.update(signingInput);
            return verifier.verify(sigBytes);
        } catch (final GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Extracts the RFC 8292 audience ({@code scheme://host[:port]}) from an endpoint URI.
     *
     * @param endpoint push subscription endpoint URI
     * @return origin string
     */
    public static String audienceOf(final URI endpoint) {
        final var scheme = endpoint.getScheme().toLowerCase(java.util.Locale.ROOT);
        final var host = endpoint.getHost();
        final var port = endpoint.getPort();
        final boolean includePort = port > 0 && !isDefaultPort(scheme, port);
        return includePort ? scheme + "://" + host + ":" + port : scheme + "://" + host;
    }

    private static boolean isDefaultPort(final String scheme, final int port) {
        return "https".equals(scheme) && port == 443
                || "http".equals(scheme) && port == 80;
    }

    @Override
    public String toString() {
        final var mat = cached;
        return "VapidKeys[subject=" + subject
                + ", persistent=" + (keyFile != null)
                + ", initialized=" + (mat != null) + "]";
    }

    private KeyMaterial material() {
        final var existing = cached;
        if (existing != null) {
            return existing;
        }
        synchronized (lock) {
            if (cached != null) {
                return cached;
            }
            cached = loadOrGenerate();
            return cached;
        }
    }

    private KeyMaterial loadOrGenerate() {
        if (keyFile != null && Files.isRegularFile(keyFile)) {
            return readFromFile(keyFile);
        }
        final var generated = generateNew();
        if (keyFile != null) {
            writeToFile(keyFile, generated);
            LOG.info("Generated and persisted VAPID keypair in " + keyFile.getFileName());
        }
        return generated;
    }

    private static KeyMaterial generateNew() {
        try {
            final var gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(new ECGenParameterSpec("secp256r1"));
            final var pair = gen.generateKeyPair();
            final var pub = (ECPublicKey) pair.getPublic();
            final var priv = (ECPrivateKey) pair.getPrivate();
            final var pubB64 = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(WebPushEncryptor.encodeUncompressedPublicKey(pub));
            return new KeyMaterial(pub, priv, pubB64);
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException("Unable to generate ES256 VAPID keypair", e);
        }
    }

    private static KeyMaterial readFromFile(final Path file) {
        try {
            final var text = Files.readString(file, StandardCharsets.UTF_8);
            final var persisted = GSON.fromJson(text, PersistedVapidKeys.class);
            if (persisted == null || persisted.publicKey() == null || persisted.privateKey() == null) {
                throw new IllegalStateException("Malformed VAPID key file: " + file.getFileName());
            }
            final var pubBytes = Base64.getUrlDecoder().decode(persisted.publicKey().trim());
            final var privBytes = Base64.getUrlDecoder().decode(persisted.privateKey().trim());
            final var pub = WebPushEncryptor.decodeUncompressedPublicKey(pubBytes);
            final var priv = (ECPrivateKey) KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(privBytes));
            if (!keyPairMatches(pub, priv)) {
                LOG.severe("Persisted VAPID public key does not match private key in " + file.getFileName()
                        + "; restore a matching keypair or delete the file to regenerate");
                throw new IllegalStateException(
                        "Persisted VAPID public key does not match private key in " + file.getFileName());
            }
            final var canonicalPub = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(WebPushEncryptor.encodeUncompressedPublicKey(pub));
            return new KeyMaterial(pub, priv, canonicalPub);
        } catch (final IOException e) {
            throw new UncheckedIOException("Unable to read VAPID key file", e);
        } catch (final GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Unable to decode VAPID key file", e);
        }
    }

    private static boolean keyPairMatches(final ECPublicKey publicKey, final ECPrivateKey privateKey) {
        if (Objects.isNull(publicKey) || Objects.isNull(privateKey)) {
            return false;
        }
        final var pubParams = publicKey.getParams();
        final var privParams = privateKey.getParams();
        if (pubParams == null || privParams == null || !pubParams.getOrder().equals(privParams.getOrder())) {
            return false;
        }
        try {
            final var signer = Signature.getInstance("SHA256withECDSAinP1363Format");
            signer.initSign(privateKey);
            signer.update(KEYPAIR_CHECK_PROBE);
            final var sig = signer.sign();

            final var verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
            verifier.initVerify(publicKey);
            verifier.update(KEYPAIR_CHECK_PROBE);
            return verifier.verify(sig);
        } catch (final GeneralSecurityException e) {
            return false;
        }
    }

    private static void writeToFile(final Path file, final KeyMaterial material) {
        try {
            final var parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            final var privB64 = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(material.privateKey().getEncoded());
            final var json = GSON.toJson(new PersistedVapidKeys(material.publicKeyBase64Url(), privB64)) + "\n";
            final var bytes = json.getBytes(StandardCharsets.UTF_8);
            final var tmp = file.resolveSibling(file.getFileName().toString() + ".tmp." + System.nanoTime());
            try {
                writeRestricted(tmp, bytes);
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (final IOException atomicUnsupported) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                enforceOwnerOnlyPermissions(file);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Unable to persist VAPID key file", e);
        }
    }

    private static void writeRestricted(final Path path, final byte[] bytes) throws IOException {
        try (final var channel = Files.newByteChannel(
                path,
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                PosixFilePermissions.asFileAttribute(OWNER_READ_WRITE))) {
            final var buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                channel.write(buf);
            }
        } catch (final UnsupportedOperationException e) {
            Files.write(path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }
    }

    private static void enforceOwnerOnlyPermissions(final Path path) {
        try {
            Files.setPosixFilePermissions(path, OWNER_READ_WRITE);
        } catch (final UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystems (for example Windows) do not support mode bits.
        }
    }

    private static String signJwt(
            final ECPrivateKey privateKey,
            final String audience,
            final String subject,
            final Instant now) {
        final var claims = new LinkedHashMap<String, Object>();
        claims.put("aud", audience);
        claims.put("exp", now.getEpochSecond() + TOKEN_LIFETIME_SECONDS);
        claims.put("sub", subject);
        final var payloadB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(GSON.toJson(claims).getBytes(StandardCharsets.UTF_8));
        final var signingInput = JWT_HEADER_B64 + "." + payloadB64;
        try {
            final var signature = Signature.getInstance("SHA256withECDSAinP1363Format");
            signature.initSign(privateKey);
            signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            final var rawSig = signature.sign();
            final var sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(rawSig);
            return signingInput + "." + sigB64;
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException("Unable to sign VAPID JWT", e);
        }
    }

    private static boolean isValidSubject(final String candidate) {
        try {
            final var uri = URI.create(candidate);
            final var scheme = uri.getScheme();
            return "mailto".equalsIgnoreCase(scheme)
                    || "https".equalsIgnoreCase(scheme) && uri.getHost() != null && !uri.getHost().isBlank();
        } catch (final IllegalArgumentException e) {
            return false;
        }
    }

    private record PersistedVapidKeys(String publicKey, String privateKey) {
    }

    private record KeyMaterial(ECPublicKey publicKey, ECPrivateKey privateKey, String publicKeyBase64Url) {
        @Override
        public String toString() {
            return "KeyMaterial[publicKey=" + publicKeyBase64Url + ", privateKey=[redacted]]";
        }
    }
}
