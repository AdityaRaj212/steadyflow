package dev.adityaraj.steadyflow.webhook.event;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EventTypeTest {

    @ParameterizedTest
    @ValueSource(strings = {"invoice.paid", "user_created", "a", "v2-order.shipped", "0"})
    void acceptsLowercaseLettersDigitsDotsUnderscoresAndHyphens(String type) {
        assertThat(EventType.isValid(type)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Invoice.paid", "invoice paid", "invoice/paid", "*", "invoice.*", "ünicode", " invoice"})
    void rejectsAnythingElse(String type) {
        assertThat(EventType.isValid(type)).isFalse();
    }

    @org.junit.jupiter.api.Test
    void allowsUpTo64Characters() {
        assertThat(EventType.isValid("a".repeat(64))).isTrue();
        assertThat(EventType.isValid("a".repeat(65))).isFalse();
        assertThat(EventType.isValid(null)).isFalse();
    }

    @org.junit.jupiter.api.Test
    void subscriptionsAlsoAcceptTheWildcard() {
        assertThat(EventType.isValidSubscription("*")).isTrue();
        assertThat(EventType.isValidSubscription("invoice.paid")).isTrue();
        assertThat(EventType.isValidSubscription("invoice.*")).isFalse();
    }
}
