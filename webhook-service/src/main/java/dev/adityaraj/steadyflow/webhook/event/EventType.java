package dev.adityaraj.steadyflow.webhook.event;

import java.util.regex.Pattern;

/**
 * Event types are free-form labels such as {@code invoice.paid}: lowercase letters, digits, {@code .},
 * {@code _} and {@code -}, up to 64 characters (design.md section 4). Endpoints may subscribe to {@code *}.
 */
public final class EventType {

    public static final String ALL = "*";
    private static final Pattern VALID = Pattern.compile("[a-z0-9._-]{1,64}");

    private EventType() {
    }

    public static boolean isValid(String type) {
        return type != null && VALID.matcher(type).matches();
    }

    public static boolean isValidSubscription(String type) {
        return ALL.equals(type) || isValid(type);
    }
}
