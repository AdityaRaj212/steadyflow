package dev.adityaraj.steadyflow.webhook.auth;

import java.util.HexFormat;
import java.util.Optional;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code steadyflow.operator.key-hash}: the hex SHA-256 of the operator key (ADR 0008). Only the hash is
 * configured, so the plaintext operator key isn't stored on the server. Unset means the operator API is closed.
 */
@ConfigurationProperties("steadyflow.operator")
public record OperatorProperties(String keyHash) {

    public OperatorProperties {
        if (keyHash != null && !keyHash.isBlank() && !keyHash.strip().matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("steadyflow.operator.key-hash must be 64 hex characters (a SHA-256)");
        }
    }

    Optional<byte[]> hashBytes() {
        if (keyHash == null || keyHash.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(HexFormat.of().parseHex(keyHash.strip().toLowerCase()));
    }
}
