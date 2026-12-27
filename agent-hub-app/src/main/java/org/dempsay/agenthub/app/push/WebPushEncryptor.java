package org.dempsay.agenthub.app.push;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * RFC 8291 ({@code aes128gcm} / RFC 8188) Web Push payload encryption using JDK JCA only.
 *
 * <p>Implements ECDH on NIST P-256 ({@code secp256r1}), HKDF-SHA-256 key derivation with
 * {@code "WebPush: info\0"}, {@code "Content-Encoding: aes128gcm\0"}, and
 * {@code "Content-Encoding: nonce\0"}, and single-record AES-128-GCM encryption.
 *
 * @since 1.1.0
 */
public final class WebPushEncryptor {
    /** Default RFC 8188 record size (4096 bytes). */
    public static final int DEFAULT_RECORD_SIZE = 4096;

    /** Salt length in bytes (RFC 8188 §2.1). */
    public static final int SALT_LENGTH = 16;

    /** Uncompressed P-256 public key length in bytes (0x04 || X || Y). */
    public static final int UNCOMPRESSED_KEY_LENGTH = 65;

    /** RFC 8188 aes128gcm header size when keyid is a 65-byte uncompressed P-256 key. */
    public static final int HEADER_LENGTH = SALT_LENGTH + 4 + 1 + UNCOMPRESSED_KEY_LENGTH;

    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_TAG_BYTES = 16;
    private static final byte FINAL_RECORD_DELIMITER = 0x02;

    private static final byte[] WEBPUSH_INFO_PREFIX = "WebPush: info\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CEK_INFO = "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NONCE_INFO = "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII);

    private static final ECParameterSpec P256_SPEC = loadP256Spec();
    private static final SecureRandom RANDOM = new SecureRandom();

    private WebPushEncryptor() {
    }

    /**
     * Encrypts {@code plaintext} for the subscriber identified by {@code uaPublicKeyBytes}
     * (65-byte uncompressed P-256 point) and {@code authSecret} (16 bytes), generating a fresh
     * ephemeral P-256 keypair and 16-byte random salt.
     *
     * @param plaintext UTF-8 payload bytes
     * @param uaPublicKeyBytes 65-byte uncompressed user-agent P-256 public key
     * @param authSecret 16-byte authentication secret
     * @return RFC 8291 {@code aes128gcm} content-coding body (header + ciphertext + GCM tag)
     * @throws GeneralSecurityException on cryptographic failure
     */
    public static byte[] encrypt(
            final byte[] plaintext,
            final byte[] uaPublicKeyBytes,
            final byte[] authSecret) throws GeneralSecurityException {
        final var gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
        final var asKeyPair = gen.generateKeyPair();
        final var salt = new byte[SALT_LENGTH];
        RANDOM.nextBytes(salt);
        return encrypt(plaintext, uaPublicKeyBytes, authSecret, asKeyPair, salt, DEFAULT_RECORD_SIZE);
    }

    /**
     * Deterministic RFC 8291 {@code aes128gcm} encryption with caller-supplied ephemeral keypair,
     * salt, and record size. Used by {@link #encrypt(byte[], byte[], byte[])} and by RFC 8291
     * Appendix A known-answer tests.
     *
     * @param plaintext payload bytes
     * @param uaPublicKeyBytes 65-byte uncompressed user-agent P-256 public key
     * @param authSecret 16-byte authentication secret
     * @param asKeyPair application-server ephemeral P-256 keypair
     * @param salt 16-byte salt
     * @param recordSize RFC 8188 record size (must exceed {@code plaintext.length + 1 + 16})
     * @return RFC 8291 {@code aes128gcm} body
     * @throws GeneralSecurityException on cryptographic failure
     */
    public static byte[] encrypt(
            final byte[] plaintext,
            final byte[] uaPublicKeyBytes,
            final byte[] authSecret,
            final KeyPair asKeyPair,
            final byte[] salt,
            final int recordSize) throws GeneralSecurityException {
        if (uaPublicKeyBytes == null || uaPublicKeyBytes.length != UNCOMPRESSED_KEY_LENGTH
                || uaPublicKeyBytes[0] != 0x04) {
            throw new IllegalArgumentException("uaPublicKeyBytes must be a 65-byte uncompressed P-256 point");
        }
        if (authSecret == null || authSecret.length != 16) {
            throw new IllegalArgumentException("authSecret must be 16 bytes");
        }
        if (salt == null || salt.length != SALT_LENGTH) {
            throw new IllegalArgumentException("salt must be 16 bytes");
        }
        final int paddedLength = plaintext.length + 1;
        if (recordSize < paddedLength + GCM_TAG_BYTES) {
            throw new IllegalArgumentException("recordSize too small for payload");
        }

        final var uaPublicKey = decodeUncompressedPublicKey(uaPublicKeyBytes);
        final var asPrivateKey = (ECPrivateKey) asKeyPair.getPrivate();
        final var asPublicKeyBytes = encodeUncompressedPublicKey((ECPublicKey) asKeyPair.getPublic());

        // RFC 8291 §3.3: ECDH shared secret and IKM derivation
        final var ecdhSecret = ecdh(asPrivateKey, uaPublicKey);
        final var prkKey = hkdfExtract(authSecret, ecdhSecret);
        final var keyInfo = concat(WEBPUSH_INFO_PREFIX, uaPublicKeyBytes, asPublicKeyBytes);
        final var ikm = hkdfExpand(prkKey, keyInfo, 32);

        // RFC 8291 §3.4: CEK and NONCE derivation
        final var prk = hkdfExtract(salt, ikm);
        final var cek = hkdfExpand(prk, CEK_INFO, 16);
        final var nonce = hkdfExpand(prk, NONCE_INFO, 12);

        // RFC 8188 §2: plaintext || 0x02 (final record delimiter, zero extra padding)
        final var padded = new byte[paddedLength];
        System.arraycopy(plaintext, 0, padded, 0, plaintext.length);
        padded[plaintext.length] = FINAL_RECORD_DELIMITER;

        final var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        final var ciphertext = cipher.doFinal(padded);

        // RFC 8188 §2.1 header: salt (16) || rs (4) || idlen (1) || keyid (65)
        final var out = ByteBuffer.allocate(HEADER_LENGTH + ciphertext.length);
        out.put(salt);
        out.putInt(recordSize);
        out.put((byte) asPublicKeyBytes.length);
        out.put(asPublicKeyBytes);
        out.put(ciphertext);
        return out.array();
    }

    /**
     * Decrypts a single-record RFC 8291 {@code aes128gcm} body using the subscriber's private key
     * and auth secret. Useful for verifying round-trip encryption and privacy invariants in tests.
     *
     * @param encrypted RFC 8291 {@code aes128gcm} body
     * @param uaPrivateKey subscriber P-256 private key
     * @param uaPublicKeyBytes subscriber 65-byte uncompressed P-256 public key
     * @param authSecret subscriber 16-byte authentication secret
     * @return decrypted plaintext bytes
     * @throws GeneralSecurityException on decryption or authentication failure
     */
    public static byte[] decrypt(
            final byte[] encrypted,
            final ECPrivateKey uaPrivateKey,
            final byte[] uaPublicKeyBytes,
            final byte[] authSecret) throws GeneralSecurityException {
        if (encrypted == null || encrypted.length <= HEADER_LENGTH + GCM_TAG_BYTES) {
            throw new IllegalArgumentException("encrypted payload is too short");
        }
        final var buf = ByteBuffer.wrap(encrypted);
        final var salt = new byte[SALT_LENGTH];
        buf.get(salt);
        buf.getInt(); // recordSize
        final int idLen = Byte.toUnsignedInt(buf.get());
        if (idLen != UNCOMPRESSED_KEY_LENGTH) {
            throw new IllegalArgumentException("unexpected keyid length: " + idLen);
        }
        final var asPublicKeyBytes = new byte[idLen];
        buf.get(asPublicKeyBytes);
        final var ciphertext = new byte[buf.remaining()];
        buf.get(ciphertext);

        final var asPublicKey = decodeUncompressedPublicKey(asPublicKeyBytes);
        final var ecdhSecret = ecdh(uaPrivateKey, asPublicKey);
        final var prkKey = hkdfExtract(authSecret, ecdhSecret);
        final var keyInfo = concat(WEBPUSH_INFO_PREFIX, uaPublicKeyBytes, asPublicKeyBytes);
        final var ikm = hkdfExpand(prkKey, keyInfo, 32);

        final var prk = hkdfExtract(salt, ikm);
        final var cek = hkdfExpand(prk, CEK_INFO, 16);
        final var nonce = hkdfExpand(prk, NONCE_INFO, 12);

        final var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
        final var padded = cipher.doFinal(ciphertext);

        // Strip trailing 0x00 padding bytes and the 0x02 final-record delimiter (RFC 8188 §2).
        int end = padded.length - 1;
        while (end >= 0 && padded[end] == 0x00) {
            end--;
        }
        if (end < 0 || padded[end] != FINAL_RECORD_DELIMITER) {
            throw new GeneralSecurityException("missing RFC 8188 final record delimiter");
        }
        return Arrays.copyOf(padded, end);
    }

    /**
     * Encodes a P-256 {@link ECPublicKey} in 65-byte uncompressed SEC 1 format ({@code 0x04 || X || Y}).
     *
     * @param publicKey P-256 public key
     * @return 65-byte uncompressed encoding
     */
    public static byte[] encodeUncompressedPublicKey(final ECPublicKey publicKey) {
        final var point = publicKey.getW();
        final var out = new byte[UNCOMPRESSED_KEY_LENGTH];
        out[0] = 0x04;
        copyUnsigned32(point.getAffineX(), out, 1);
        copyUnsigned32(point.getAffineY(), out, 33);
        return out;
    }

    /**
     * Decodes a 65-byte uncompressed SEC 1 P-256 public key into an {@link ECPublicKey}.
     *
     * @param uncompressed 65-byte key starting with {@code 0x04}
     * @return decoded P-256 public key
     * @throws GeneralSecurityException if the key bytes cannot be decoded
     */
    public static ECPublicKey decodeUncompressedPublicKey(final byte[] uncompressed)
            throws GeneralSecurityException {
        if (uncompressed == null || uncompressed.length != UNCOMPRESSED_KEY_LENGTH || uncompressed[0] != 0x04) {
            throw new IllegalArgumentException("Expected 65-byte uncompressed P-256 public key");
        }
        final var x = new BigInteger(1, Arrays.copyOfRange(uncompressed, 1, 33));
        final var y = new BigInteger(1, Arrays.copyOfRange(uncompressed, 33, 65));
        final var spec = new ECPublicKeySpec(new ECPoint(x, y), P256_SPEC);
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(spec);
    }

    /**
     * Decodes a raw 32-byte big-endian P-256 private scalar into an {@link ECPrivateKey}.
     *
     * @param rawScalar 32-byte unsigned private scalar
     * @return decoded P-256 private key
     * @throws GeneralSecurityException if the key cannot be constructed
     */
    public static ECPrivateKey decodeRawPrivateKey(final byte[] rawScalar) throws GeneralSecurityException {
        final var s = new BigInteger(1, rawScalar);
        final var spec = new ECPrivateKeySpec(s, P256_SPEC);
        return (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(spec);
    }

    static byte[] ecdh(final ECPrivateKey privateKey, final ECPublicKey publicKey) throws GeneralSecurityException {
        final var agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(privateKey);
        agreement.doPhase(publicKey, true);
        return agreement.generateSecret();
    }

    static byte[] hkdfExtract(final byte[] salt, final byte[] ikm) throws GeneralSecurityException {
        final var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        return mac.doFinal(ikm);
    }

    static byte[] hkdfExpand(final byte[] prk, final byte[] info, final int length) throws GeneralSecurityException {
        if (length <= 0 || length > 32) {
            throw new IllegalArgumentException("HKDF-Expand supports 1..32 bytes: " + length);
        }
        final var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update(info);
        mac.update((byte) 0x01);
        return Arrays.copyOf(mac.doFinal(), length);
    }

    private static byte[] concat(final byte[]... parts) {
        final var out = new ByteArrayOutputStream();
        for (final var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static void copyUnsigned32(final BigInteger value, final byte[] dest, final int destPos) {
        final var raw = value.toByteArray();
        if (raw.length == 32) {
            System.arraycopy(raw, 0, dest, destPos, 32);
        } else if (raw.length == 33 && raw[0] == 0) {
            System.arraycopy(raw, 1, dest, destPos, 32);
        } else if (raw.length < 32) {
            System.arraycopy(raw, 0, dest, destPos + (32 - raw.length), raw.length);
        } else {
            throw new IllegalArgumentException("Coordinate exceeds 32 bytes: " + raw.length);
        }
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
