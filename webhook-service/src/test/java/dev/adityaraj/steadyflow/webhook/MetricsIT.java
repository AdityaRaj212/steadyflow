package dev.adityaraj.steadyflow.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.webhook.circuit.CircuitBreaker;
import dev.adityaraj.steadyflow.webhook.delivery.DeliveryStep;
import dev.adityaraj.steadyflow.webhook.ratelimit.RateLimitMetrics;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Design.md section 9 and ADR 0026, end to end through Actuator: each documented meter exists on the management
 * port and not on the API port, and each changes when what it measures happens. Counters are compared before and
 * after, because the app is shared by the tests in this class. Rate-limit refusals are checked in RateLimitIT,
 * which already produces each kind.
 */
class MetricsIT {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        // The receiver hangs for 3 s in HANG mode, longer than the 1 s request timeout.
        app = WebhookTestApp.isolated(Duration.ofSeconds(3),
                "--steadyflow.http.request-timeout=1s",
                "--steadyflow.circuit.failure-threshold=2",
                "--steadyflow.circuit.open-base=1s",
                "--steadyflow.circuit.open-cap=2s",
                "--steadyflow.circuit.probe-lease=5s",
                "--steadyflow.circuit.defer-jitter=100ms",
                "--steadyflow.engine.retry.base=100ms",
                "--steadyflow.engine.retry.max-attempts=3",
                "--steadyflow.worker.gauge-refresh=100ms");
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void healthAndEveryDocumentedMeterAreOnTheManagementPortOnly() {
        assertThat(app.management("/actuator/health").status()).isEqualTo(200);
        WebhookTestApp.Reply names = app.management("/actuator/metrics");
        assertThat(names.status()).isEqualTo(200);
        assertThat(names.json().get("names").valueStream().map(n -> n.asString()).toList()).contains(
                EngineMetrics.CLAIMED, EngineMetrics.COMPLETED, EngineMetrics.RETRIED, EngineMetrics.DEFERRED,
                EngineMetrics.DEAD_LETTERED, EngineMetrics.LEASE_EXPIRED, EngineMetrics.LEASE_LOST,
                EngineMetrics.LATENESS, EngineMetrics.OLDEST_DUE_AGE, EngineMetrics.DLQ_SIZE,
                DeliveryStep.DURATION, CircuitBreaker.TRANSITIONS, RateLimitMetrics.REJECTED);

        await("the queue gauges' first refresh", () -> app.metric(EngineMetrics.OLDEST_DUE_AGE, "VALUE") >= 0);
        assertThat(app.metric(EngineMetrics.DLQ_SIZE, "VALUE")).isNotNaN();

        assertThat(app.get("/actuator/health", null).status()).as("the API port serves only the API").isEqualTo(404);
        assertThat(app.get("/actuator/metrics", null).status()).isEqualTo(404);
    }

    @Test
    void aDeliveredEventIsClaimedTimedAndCountedAsCompleted() {
        String key = app.newTenant("metrics-ok");
        app.newReceiverEndpoint(key, "ok-" + UUID.randomUUID(), List.of("metrics.ok"));
        double claimed = count(EngineMetrics.CLAIMED);
        double completed = count(EngineMetrics.COMPLETED);
        double lateness = app.metric(EngineMetrics.LATENESS, "COUNT");
        double succeeded = duration("success");

        assertThat(app.postEvent(key, "ok-1", "metrics.ok", "{}").status()).isEqualTo(202);

        await("the step to be counted as completed", () -> count(EngineMetrics.COMPLETED) >= completed + 1);
        assertThat(count(EngineMetrics.CLAIMED)).isGreaterThanOrEqualTo(claimed + 1);
        assertThat(app.metric(EngineMetrics.LATENESS, "COUNT")).isGreaterThanOrEqualTo(lateness + 1);
        assertThat(duration("success")).isGreaterThanOrEqualTo(succeeded + 1);
    }

    @Test
    void aFailingEndpointCountsRetriesOpensItsCircuitAndDeadLettersAndTheGaugeSeesIt() {
        String key = app.newTenant("metrics-fail");
        String name = "fail-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("metrics.fail"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        double retried = count(EngineMetrics.RETRIED);
        double httpErrors = duration("http_error");
        double opened = transitions("CLOSED", "OPEN");
        double probed = transitions("OPEN", "HALF_OPEN");
        double probeFailed = transitions("HALF_OPEN", "OPEN");
        double deadLettered = count(EngineMetrics.DEAD_LETTERED);
        double deferred = count(EngineMetrics.DEFERRED);
        double closed = transitions("HALF_OPEN", "CLOSED");

        // Two failures open the circuit; the third attempt is the probe, which fails and uses up the attempts.
        app.postEvent(key, "fail-1", "metrics.fail", "{}");
        await("the delivery to be dead-lettered", () -> count(EngineMetrics.DEAD_LETTERED) >= deadLettered + 1);
        assertThat(count(EngineMetrics.RETRIED)).isGreaterThanOrEqualTo(retried + 2);
        assertThat(duration("http_error")).isGreaterThanOrEqualTo(httpErrors + 3);
        assertThat(transitions("CLOSED", "OPEN")).isGreaterThanOrEqualTo(opened + 1);
        assertThat(transitions("OPEN", "HALF_OPEN")).isGreaterThanOrEqualTo(probed + 1);
        assertThat(transitions("HALF_OPEN", "OPEN")).isGreaterThanOrEqualTo(probeFailed + 1);
        await("the dead-letter gauge to count it", () -> app.metric(EngineMetrics.DLQ_SIZE, "VALUE") >= 1);

        // The circuit is open again, so the next delivery is held back first, then delivered once it recovers.
        String second = eventId(app.postEvent(key, "fail-2", "metrics.fail", "{}"));
        await("a deferral by the open circuit", () -> count(EngineMetrics.DEFERRED) >= deferred + 1);
        app.receiver.setMode(name, TestReceiver.Mode.OK);
        await("the circuit to close", () -> transitions("HALF_OPEN", "CLOSED") >= closed + 1);
        awaitFinished(key, second);
    }

    @Test
    void aCircuitTransitionIsCountedOnlyIfItsTransactionCommits() {
        String key = app.newTenant("metrics-rollback");
        UUID endpoint = app.newReceiverEndpoint(key, "rollback-" + UUID.randomUUID(), List.of("metrics.rollback"));
        CircuitBreaker circuit = app.context.getBean(CircuitBreaker.class);
        TransactionTemplate transaction = new TransactionTemplate(app.context.getBean(PlatformTransactionManager.class));
        CircuitBreaker.Permission.Call call = new CircuitBreaker.Permission.Call(OptionalLong.empty(), true);
        double opened = transitions("CLOSED", "OPEN");

        // Two failures open the circuit (threshold 2), as in a completion hook, but the transaction rolls back.
        transaction.executeWithoutResult(status -> {
            circuit.record(endpoint, call, 500, "test");
            circuit.record(endpoint, call, 500, "test");
            status.setRollbackOnly();
        });
        assertThat(transitions("CLOSED", "OPEN")).as("rolled back, so not counted").isEqualTo(opened);

        transaction.executeWithoutResult(status -> {
            circuit.record(endpoint, call, 500, "test");
            circuit.record(endpoint, call, 500, "test");
        });
        assertThat(transitions("CLOSED", "OPEN")).isEqualTo(opened + 1);
    }

    @Test
    void aHangingEndpointIsTimedAsATimeout() {
        String key = app.newTenant("metrics-hang");
        String name = "hang-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("metrics.hang"));
        app.receiver.setMode(name, TestReceiver.Mode.HANG);
        double timeouts = duration("timeout");
        String event = eventId(app.postEvent(key, "hang-1", "metrics.hang", "{}"));
        await("a timed-out request", () -> duration("timeout") >= timeouts + 1);
        assertThat(app.metric(DeliveryStep.DURATION, "MAX", "outcome:timeout"))
                .as("seconds: at least the 1 s request timeout").isGreaterThanOrEqualTo(1.0);
        app.receiver.setMode(name, TestReceiver.Mode.OK);
        awaitFinished(key, event);
    }

    /**
     * Waits until the event's delivery is DELIVERED or DEAD_LETTERED, so it sends nothing more while the next
     * test compares counters.
     */
    private static void awaitFinished(String key, String eventId) {
        await("event " + eventId + " to finish", () -> List.of("DELIVERED", "DEAD_LETTERED").contains(
                app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0).get("status").asString()));
    }

    private static String eventId(WebhookTestApp.Reply reply) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        return reply.json().get("event_id").asString();
    }

    private static double count(String name) {
        return app.metric(name, "COUNT");
    }

    private static double duration(String outcome) {
        return app.metric(DeliveryStep.DURATION, "COUNT", "outcome:" + outcome);
    }

    private static double transitions(String from, String to) {
        return app.metric(CircuitBreaker.TRANSITIONS, "COUNT", "from:" + from, "to:" + to);
    }

    private static void await(String what, BooleanSupplier condition) {
        WebhookTestApp.await(what, WAIT, condition);
    }
}
