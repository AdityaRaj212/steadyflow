package dev.adityaraj.steadyflow.webhook.delivery;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * An endpoint's HMAC key. Shown to the tenant once, as {@code whsec_<base64>} (Standard Webhooks, ADR 0010).
 * The HMAC key is the base64-decoded part after the prefix.
 */
public final class SigningSecret {

    private static final String PREFIX = "whsec_";
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] key;

    private SigningSecret(byte[] key) {
        this.key = key.clone();
    }

    public static SigningSecret generate() {
        byte[] key = new byte[KEY_BYTES];
        RANDOM.nextBytes(key);
        return new SigningSecret(key);
    }

    public static SigningSecret ofKey(byte[] key) {
        return new SigningSecret(key);
    }

    /** Accepts the displayed form, with or without the prefix. */
    public static SigningSecret parse(String text) {
        String encoded = text.startsWith(PREFIX) ? text.substring(PREFIX.length()) : text;
        return new SigningSecret(Base64.getDecoder().decode(encoded));
    }

    public byte[] key() {
        return key.clone();
    }

    /** The form returned to the tenant at creation. Never log it. */
    public String display() {
        return PREFIX + Base64.getEncoder().encodeToString(key);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SigningSecret s && Arrays.equals(key, s.key);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(key);
    }

    @Override
    public String toString() {
        return "SigningSecret[redacted]";
    }
}
