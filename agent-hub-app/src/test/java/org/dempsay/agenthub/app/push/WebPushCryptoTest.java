package org.dempsay.agenthub.app.push;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.dempsay.aether.api.store.AetherPersisted;
import org.dempsay.aether.api.store.AetherResourceMetadata;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;
import org.dempsay.agenthub.core.port.PushKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Cryptographic tests for RFC 8291 ({@code aes128gcm}) payload encryption and RFC 8292 (VAPID)
 * ES256 key persistence and JWT signing.
 */
class WebPushCryptoTest {

    // RFC 8291 Appendix A test vector inputs (exact base64url values from the RFC).
    private static final String RFC8291_PLAINTEXT = "When I grow up, I want to be a watermelon";
    private static final String RFC8291_UA_PRIVATE = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94";
    private static final String RFC8291_UA_PUBLIC =
            "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4";
    private static final String RFC8291_AS_PRIVATE = "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw";
    private static final String RFC8291_AS_PUBLIC =
            "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8";
    private static final String RFC8291_AUTH_SECRET = "BTBZMqHH6r4Tts7J_aSIgg";
    private static final String RFC8291_SALT = "DGv6ra1nlYgDCS1FRnbzlw";
    private static final int RFC8291_RECORD_SIZE = 4096;

    // RFC 8291 Appendix A expected intermediate values and final 144-byte aes128gcm body.
    private static final String RFC8291_EXPECTED_ECDH = "kyrL1jIIOHEzg3sM2ZWRHDRB62YACZhhSlknJ672kSs";
    private static final String RFC8291_EXPECTED_PRK_KEY = "Snr3JMxaHVDXHWJn5wdC52WjpCtd2EIEGBykDcZW32k";
    private static final String RFC8291_EXPECTED_IKM = "S4lYMb_L0FxCeq0WhDx813KgSYqU26kOyzWUdsXYyrg";
    private static final String RFC8291_EXPECTED_PRK = "09_eUZGrsvxChDCGRCdkLiDXrReGOEVeSCdCcPBSJSc";
    private static final String RFC8291_EXPECTED_CEK = "oIhVW04MRdy2XN9CiKLxTg";
    private static final String RFC8291_EXPECTED_NONCE = "4h_95klXJ5E_qnoN";
    private static final String RFC8291_EXPECTED_BODY =
            "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A"
            + "_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN";

    @Test
    void rfc8291AppendixAKnownAnswerTest() throws Exception {
        final var dec = Base64.getUrlDecoder();
        final var uaPrivate = WebPushEncryptor.decodeRawPrivateKey(dec.decode(RFC8291_UA_PRIVATE));
        final var uaPublicBytes = dec.decode(RFC8291_UA_PUBLIC);
        final var asPrivate = WebPushEncryptor.decodeRawPrivateKey(dec.decode(RFC8291_AS_PRIVATE));
        final var asPublic = WebPushEncryptor.decodeUncompressedPublicKey(dec.decode(RFC8291_AS_PUBLIC));
        final var asKeyPair = new KeyPair(asPublic, asPrivate);
        final var authSecret = dec.decode(RFC8291_AUTH_SECRET);
        final var salt = dec.decode(RFC8291_SALT);
        final var plaintext = RFC8291_PLAINTEXT.getBytes(StandardCharsets.UTF_8);

        // Verify intermediate RFC 8291 Appendix A derivations step by step.
        final var ecdhSecret = WebPushEncryptor.ecdh(asPrivate, WebPushEncryptor.decodeUncompressedPublicKey(uaPublicBytes));
        assertEquals(RFC8291_EXPECTED_ECDH, b64Url(ecdhSecret), "RFC 8291 Appendix A ecdh_secret");

        final var prkKey = WebPushEncryptor.hkdfExtract(authSecret, ecdhSecret);
        assertEquals(RFC8291_EXPECTED_PRK_KEY, b64Url(prkKey), "RFC 8291 Appendix A PRK_key");

        final var keyInfo = new byte[14 + 65 + 65];
        System.arraycopy("WebPush: info\0".getBytes(StandardCharsets.US_ASCII), 0, keyInfo, 0, 14);
        System.arraycopy(uaPublicBytes, 0, keyInfo, 14, 65);
        System.arraycopy(dec.decode(RFC8291_AS_PUBLIC), 0, keyInfo, 79, 65);
        final var ikm = WebPushEncryptor.hkdfExpand(prkKey, keyInfo, 32);
        assertEquals(RFC8291_EXPECTED_IKM, b64Url(ikm), "RFC 8291 Appendix A IKM");

        final var prk = WebPushEncryptor.hkdfExtract(salt, ikm);
        assertEquals(RFC8291_EXPECTED_PRK, b64Url(prk), "RFC 8291 Appendix A PRK");
        final var cek = WebPushEncryptor.hkdfExpand(prk, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
        final var nonce = WebPushEncryptor.hkdfExpand(prk, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);
        assertEquals(RFC8291_EXPECTED_CEK, b64Url(cek), "RFC 8291 Appendix A CEK");
        assertEquals(RFC8291_EXPECTED_NONCE, b64Url(nonce), "RFC 8291 Appendix A NONCE");

        // Encrypt using WebPushEncryptor deterministic overload.
        final var encrypted = WebPushEncryptor.encrypt(
                plaintext, uaPublicBytes, authSecret, asKeyPair, salt, RFC8291_RECORD_SIZE);
        assertEquals(WebPushEncryptor.HEADER_LENGTH + plaintext.length + 1 + 16, encrypted.length);

        // Verify header fields: salt (16) || rs=4096 (4) || idlen=65 (1) || as_public (65)
        assertArrayEquals(salt, java.util.Arrays.copyOfRange(encrypted, 0, 16));
        assertArrayEquals(new byte[] { 0x00, 0x00, 0x10, 0x00 }, java.util.Arrays.copyOfRange(encrypted, 16, 20));
        assertEquals(65, Byte.toUnsignedInt(encrypted[20]));
        assertArrayEquals(dec.decode(RFC8291_AS_PUBLIC), java.util.Arrays.copyOfRange(encrypted, 21, 86));

        // Verify full 144-byte encrypted body matches RFC 8291 Appendix A exact bytes and decrypts back.
        assertEquals(RFC8291_EXPECTED_BODY, b64Url(encrypted), "RFC 8291 Appendix A full aes128gcm body");
        final var decrypted = WebPushEncryptor.decrypt(encrypted, uaPrivate, uaPublicBytes, authSecret);
        assertEquals(RFC8291_PLAINTEXT, new String(decrypted, StandardCharsets.UTF_8));
    }

    @Test
    void encryptAndDecryptRoundTripWithFreshRandomKeys() throws Exception {
        final var gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        final var uaPair = gen.generateKeyPair();
        final var uaPublicBytes = WebPushEncryptor.encodeUncompressedPublicKey((ECPublicKey) uaPair.getPublic());
        final var authSecret = new byte[16];
        new java.security.SecureRandom().nextBytes(authSecret);

        final var json = "{\"kind\":\"mention\",\"url\":\"/channels/11111111-1111-1111-1111-111111111111?thread=22222222-2222-2222-2222-222222222222\"}";
        final var first = WebPushEncryptor.encrypt(json.getBytes(StandardCharsets.UTF_8), uaPublicBytes, authSecret);
        final var second = WebPushEncryptor.encrypt(json.getBytes(StandardCharsets.UTF_8), uaPublicBytes, authSecret);

        // Random salt + ephemeral key ensures two encryptions of identical plaintext differ.
        assertNotEquals(b64Url(first), b64Url(second));

        final var decrypted1 = WebPushEncryptor.decrypt(first, (ECPrivateKey) uaPair.getPrivate(), uaPublicBytes, authSecret);
        final var decrypted2 = WebPushEncryptor.decrypt(second, (ECPrivateKey) uaPair.getPrivate(), uaPublicBytes, authSecret);
        assertEquals(json, new String(decrypted1, StandardCharsets.UTF_8));
        assertEquals(json, new String(decrypted2, StandardCharsets.UTF_8));
    }

    @Test
    void vapidKeysPersistWithOwnerOnlyPermissionsAndNeverLeakPrivateKey(@TempDir final Path dataDir) throws Exception {
        final var first = new VapidKeys(dataDir, "mailto:ops@example.com");
        final var pub1 = first.publicKeyBase64Url();

        final var decodedPub = Base64.getUrlDecoder().decode(pub1);
        assertEquals(65, decodedPub.length, "VAPID public key must be 65-byte uncompressed P-256 point");
        assertEquals(0x04, decodedPub[0]);

        final var keyFile = dataDir.resolve(VapidKeys.KEY_FILE_NAME);
        assertTrue(Files.isRegularFile(keyFile), "VAPID key file must be persisted in dataDir");
        final var perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(keyFile));
        assertEquals("rw-------", perms, "VAPID key file must be mode 0600");

        // Reload from disk and verify identical keypair.
        final var second = new VapidKeys(dataDir, "mailto:ops@example.com");
        assertEquals(pub1, second.publicKeyBase64Url());

        // Private key material must never appear in toString().
        final var fileContent = Files.readString(keyFile, StandardCharsets.UTF_8);
        final var privateKeyB64 = JsonParser.parseString(fileContent).getAsJsonObject().get("privateKey").getAsString();
        assertFalse(first.toString().contains(privateKeyB64), "VapidKeys.toString must not leak private key");
    }

    @Test
    void vapidJwtStructureClaimsAndEs256SignatureVerify() throws Exception {
        final var keys = new VapidKeys(null, "mailto:push@example.com");
        final var now = Instant.parse("2026-12-27T12:00:00Z");
        final var endpoint = URI.create("https://fcm.googleapis.com/fcm/send/abc123?secret=query");

        final var authHeader = keys.authorizationHeader(endpoint, now);
        assertTrue(authHeader.startsWith("vapid t="), "Authorization header must use RFC 8292 vapid scheme");
        final var comma = authHeader.indexOf(", k=");
        assertTrue(comma > 0, "Authorization header must carry k=<publicKey>");
        final var jwt = authHeader.substring("vapid t=".length(), comma);
        final var headerPubKey = authHeader.substring(comma + ", k=".length());
        assertEquals(keys.publicKeyBase64Url(), headerPubKey);

        final var parts = jwt.split("\\.", -1);
        assertEquals(3, parts.length, "JWT must have 3 dot-separated parts");

        final var headerJson = JsonParser.parseString(
                new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("JWT", headerJson.get("typ").getAsString());
        assertEquals("ES256", headerJson.get("alg").getAsString());

        final var claimsJson = JsonParser.parseString(
                new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("https://fcm.googleapis.com", claimsJson.get("aud").getAsString());
        assertEquals(now.getEpochSecond() + VapidKeys.TOKEN_LIFETIME_SECONDS, claimsJson.get("exp").getAsLong());
        assertEquals("mailto:push@example.com", claimsJson.get("sub").getAsString());

        final var sigBytes = Base64.getUrlDecoder().decode(parts[2]);
        assertEquals(64, sigBytes.length, "ES256 JWS signature must be 64-byte IEEE P1363 R||S");

        final var reconstructedPub = WebPushEncryptor.decodeUncompressedPublicKey(
                Base64.getUrlDecoder().decode(headerPubKey));
        assertTrue(VapidKeys.verifyJwtSignature(jwt, reconstructedPub), "VAPID JWT signature must verify");
        assertFalse(VapidKeys.verifyJwtSignature(parts[0] + "." + parts[1] + "x." + parts[2], reconstructedPub),
                "Tampered VAPID JWT must fail verification");
    }

    @Test
    void vapidKeysFailsLoudlyWhenPersistedPublicAndPrivateKeysMismatch(@TempDir final Path dataDir) throws Exception {
        final var gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        final var pairA = gen.generateKeyPair();
        final var pairB = gen.generateKeyPair();

        final var pubA = b64Url(WebPushEncryptor.encodeUncompressedPublicKey((ECPublicKey) pairA.getPublic()));
        final var privB = b64Url(pairB.getPrivate().getEncoded());
        Files.writeString(
                dataDir.resolve(VapidKeys.KEY_FILE_NAME),
                "{\"publicKey\":\"" + pubA + "\",\"privateKey\":\"" + privB + "\"}\n",
                StandardCharsets.UTF_8);

        final var logger = Logger.getLogger(VapidKeys.class.getName());
        final var records = new CopyOnWriteArrayList<LogRecord>();
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(capture);
        try {
            final var keys = new VapidKeys(dataDir, "mailto:ops@example.com");
            final var error = assertThrows(IllegalStateException.class, keys::publicKeyBase64Url);
            assertTrue(error.getMessage().contains("does not match"), error.getMessage());
            assertTrue(records.stream().anyMatch(r -> r.getLevel() == Level.SEVERE
                    && r.getMessage().contains(VapidKeys.KEY_FILE_NAME)
                    && !r.getMessage().contains(privB)),
                    "Expected SEVERE log naming key file without leaking private key");
        } finally {
            logger.removeHandler(capture);
        }
    }

    @Test
    void httpWebPushTransportRejectsResolvedPrivateAndReservedAddresses() throws Exception {
        final var validEndpoint = URI.create("https://fcm.googleapis.com/fcm/send/token");
        final var publicAddr = InetAddress.getByAddress("fcm.googleapis.com", new byte[] { (byte) 142, (byte) 250, (byte) 190, 10 });
        assertDoesNotThrow(() -> HttpWebPushTransport.validateDeliveryTarget(validEndpoint, host -> new InetAddress[] { publicAddr }));

        final var forbiddenIps = List.of(
                new byte[] { 127, 0, 0, 1 },
                new byte[] { 10, 0, 0, 1 },
                new byte[] { (byte) 172, 16, 0, 1 },
                new byte[] { (byte) 192, (byte) 168, 1, 1 },
                new byte[] { (byte) 169, (byte) 254, (byte) 169, (byte) 254 },
                new byte[] { 100, 64, 0, 1 },
                new byte[] { 0, 0, 0, 0 },
                new byte[] { (byte) 224, 0, 0, 1 },
                // ::1
                new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 },
                // fe80::1
                new byte[] { (byte) 0xfe, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 },
                // fc00::1
                new byte[] { (byte) 0xfc, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 },
                // ::ffff:127.0.0.1
                new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 127, 0, 0, 1 });
        for (final var raw : forbiddenIps) {
            final var addr = InetAddress.getByAddress("fcm.googleapis.com", raw);
            assertThrows(IllegalArgumentException.class,
                    () -> HttpWebPushTransport.validateDeliveryTarget(validEndpoint, host -> new InetAddress[] { addr }),
                    "Expected rejection for resolved address: " + addr.getHostAddress());
        }
    }

    @Test
    void webPushSenderBoundedQueueDropsExcessAndLogsWarningWithoutPayload() throws Exception {
        final var gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        final var uaPair = gen.generateKeyPair();
        final var p256dh = b64Url(WebPushEncryptor.encodeUncompressedPublicKey((ECPublicKey) uaPair.getPublic()));
        final var authBytes = new byte[16];
        new SecureRandom().nextBytes(authBytes);
        final var auth = b64Url(authBytes);

        final var secretToken = "super-secret-endpoint-token-xyz";
        final var dto = PushSubscriptionDto.withDefaults(
                UUID.randomUUID().toString(),
                "https://fcm.googleapis.com/fcm/send/" + secretToken,
                p256dh,
                auth);
        final var now = Instant.parse("2026-12-27T12:00:00Z");
        final var subId = UUID.randomUUID().toString();
        final AetherResourceMetadata metadata = new AetherResourceMetadata() {
            @Override
            public String id() {
                return subId;
            }

            @Override
            public Instant createdAt() {
                return now;
            }

            @Override
            public Instant updatedAt() {
                return now;
            }

            @Override
            public String version() {
                return "1";
            }

            @Override
            public String createdBy() {
                return "system";
            }

            @Override
            public String updatedBy() {
                return "system";
            }
        };
        final AetherPersisted<PushSubscriptionDto> sub = new AetherPersisted<>() {
            @Override
            public AetherResourceMetadata metadata() {
                return metadata;
            }

            @Override
            public PushSubscriptionDto resource() {
                return dto;
            }
        };

        final var firstStarted = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var deliveredCount = new AtomicInteger();
        final var allDone = new CountDownLatch(2);
        final WebPushTransport blockingTransport = req -> {
            firstStarted.countDown();
            release.await(5, TimeUnit.SECONDS);
            deliveredCount.incrementAndGet();
            allDone.countDown();
            return 201;
        };

        final var logger = Logger.getLogger(WebPushSender.class.getName());
        final var records = new CopyOnWriteArrayList<LogRecord>();
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(capture);
        try (final var sender = new WebPushSender(new VapidKeys(null, null), blockingTransport, Clock.systemUTC(), 1, 1)) {
            final var secretUrl = "/channels/11111111-1111-1111-1111-111111111111";
            sender.sendAsync(sub, PushKind.MENTION, secretUrl);
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "first task should enter transport");
            // 1 queued + 2 dropped on full queue
            sender.sendAsync(sub, PushKind.MENTION, secretUrl);
            sender.sendAsync(sub, PushKind.MENTION, secretUrl);
            sender.sendAsync(sub, PushKind.MENTION, secretUrl);

            final var warnings = records.stream()
                    .filter(r -> r.getLevel() == Level.WARNING && r.getMessage().contains("queue full"))
                    .toList();
            assertEquals(2, warnings.size(), "Expected 2 drop-on-full warnings");
            for (final var warn : warnings) {
                final var msg = warn.getMessage();
                assertTrue(msg.contains("https://fcm.googleapis.com"), "Warning should include safe origin");
                assertFalse(msg.contains(secretToken), "Warning must never log endpoint path/token");
                assertFalse(msg.contains(secretUrl), "Warning must never log payload URL");
                assertFalse(msg.contains(p256dh), "Warning must never log p256dh");
                assertFalse(msg.contains(auth), "Warning must never log auth");
            }

            release.countDown();
            assertTrue(allDone.await(5, TimeUnit.SECONDS), "2 accepted tasks should complete");
            assertEquals(2, deliveredCount.get(), "Exactly 1 active + 1 queued task should be delivered");
        } finally {
            release.countDown();
            logger.removeHandler(capture);
        }
    }

    private static String b64Url(final byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
