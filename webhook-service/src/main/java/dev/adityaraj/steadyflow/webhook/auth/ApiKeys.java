package dev.adityaraj.steadyflow.webhook.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Tenant API keys: {@code sf_<key id>_<secret>} (ADR 0008). The key id is public and indexed; only the
 * SHA-256 of the secret is stored. A fast hash is enough because the secret is 32 random bytes, not a
 * human-chosen password, so there is nothing to brute-force.
 */
public final class ApiKeys {

    private static final String PREFIX = "sf_";
    private static final SecureRandom RANDOM = new SecureRandom();

    private ApiKeys() {
    }

    /** A freshly generated key. {@code fullKey} is shown to the tenant once and never stored. */
    public record Generated(String keyId, String fullKey, byte[] secretHash) {
        @Override
        public String toString() {
            return "ApiKeys.Generated[keyId=" + keyId + ", secret=redacted]";
        }
    }

    /** The parts of a key presented in a request. */
    public record Presented(String keyId, String secret) {
        @Override
        public String toString() {
            return "ApiKeys.Presented[keyId=" + keyId + ", secret=redacted]";
        }
    }

    public static Generated generate() {
        byte[] id = new byte[8];
        byte[] secret = new byte[32];
        RANDOM.nextBytes(id);
        RANDOM.nextBytes(secret);
        String keyId = HexFormat.of().formatHex(id);
        // base64url can contain "_", which is why parse() splits into at most three parts.
        String secretText = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        return new Generated(keyId, PREFIX + keyId + "_" + secretText, sha256(secretText));
    }

    /** The non-secret start of a key, {@code sf_<key id>}, by which a tenant recognises it in a list. */
    public static String publicPart(String keyId) {
        return PREFIX + keyId;
    }

    public static Optional<Presented> parse(String key) {
        if (key == null || !key.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String[] parts = key.substring(PREFIX.length()).split("_", 2);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Presented(parts[0], parts[1]));
    }

    /** Compares in constant time, so response timing reveals nothing about how much of the secret matched. */
    public static boolean matches(String presentedSecret, byte[] storedHash) {
        return MessageDigest.isEqual(sha256(presentedSecret), storedHash);
    }

    public static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required on every Java platform", e);
        }
    }
}
