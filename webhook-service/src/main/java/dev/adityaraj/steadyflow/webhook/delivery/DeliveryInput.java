package dev.adityaraj.steadyflow.webhook.delivery;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The delivery workflow's input, {@code {"delivery_id":"<uuid>"}}. The engine treats input as opaque JSON;
 * this one shape is small enough to write and read without a JSON library.
 */
public final class DeliveryInput {

    // PostgreSQL's jsonb normalises the text it gives back (for example, adding a space after ':').
    private static final Pattern DELIVERY_ID = Pattern.compile("\"delivery_id\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"");

    private DeliveryInput() {
    }

    public static String json(UUID deliveryId) {
        return "{\"delivery_id\":\"" + deliveryId + "\"}";
    }

    public static UUID parse(String json) {
        Matcher m = DELIVERY_ID.matcher(json == null ? "" : json);
        if (!m.find()) {
            throw new IllegalArgumentException("delivery workflow input has no delivery_id: " + json);
        }
        return UUID.fromString(m.group(1));
    }
}
