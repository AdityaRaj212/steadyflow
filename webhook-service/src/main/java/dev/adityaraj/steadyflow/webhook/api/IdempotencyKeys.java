package dev.adityaraj.steadyflow.webhook.api;

/** The {@code Idempotency-Key} header's rules, shared by every route that requires one (ADR 0009, ADR 0028). */
public final class IdempotencyKeys {

    public static final int MAX_LENGTH = 255;

    private IdempotencyKeys() {
    }

    /** @throws BadRequestException unless the key is 1 to {@value #MAX_LENGTH} printable ASCII characters */
    public static void require(String key) {
        if (key == null || key.isBlank() || key.length() > MAX_LENGTH || !key.chars().allMatch(c -> c >= 0x21 && c <= 0x7e)) {
            throw new BadRequestException("Idempotency-Key header is required: 1 to " + MAX_LENGTH
                    + " printable ASCII characters");
        }
    }
}
