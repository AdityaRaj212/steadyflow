package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * ADR 0005, following Standard Webhooks: only 2xx counts as delivered. Every other status, 3xx and 4xx
 * included, is retried until attempts run out. Connection errors and timeouts are retried too (DeliveryIT).
 */
class ResponseClassificationTest {

    @ParameterizedTest(name = "HTTP {0} delivered: {1}")
    @CsvSource({
            "200, true", "201, true", "202, true", "204, true", "299, true",
            // Redirects are never followed, so a 3xx is a failed attempt at the registered URL.
            "301, false", "302, false", "304, false", "307, false",
            // A 4xx during a receiver's bad deploy shouldn't send events straight to the dead-letter queue.
            "400, false", "401, false", "404, false", "408, false", "410, false", "429, false",
            "500, false", "502, false", "503, false", "504, false"
    })
    void onlyA2xxIsDelivered(int status, boolean delivered) {
        assertThat(new WebhookSender.Response(status, "").isSuccess()).isEqualTo(delivered);
    }
}
