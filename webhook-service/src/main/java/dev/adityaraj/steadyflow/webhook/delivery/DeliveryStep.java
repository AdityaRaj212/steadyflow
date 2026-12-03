package dev.adityaraj.steadyflow.webhook.delivery;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.api.CompletionHook;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.webhook.circuit.Bulkhead;
import dev.adityaraj.steadyflow.webhook.circuit.CircuitBreaker;
import dev.adityaraj.steadyflow.webhook.endpoint.EndpointRepository;
import dev.adityaraj.steadyflow.webhook.outbound.OutboundPolicy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * The one step of a {@code webhook.delivery} workflow (design.md section 6.3):
 * <ol>
 *   <li>load the delivery, event, endpoint and current secrets (reads only);</li>
 *   <li>check the destination against the outbound URL policy again, since DNS can change after the endpoint
 *       was saved (ADR 0018). A refused address dead-letters the delivery without a request;</li>
 *   <li>take a bulkhead slot and ask the endpoint's circuit breaker. Either can defer the delivery, which the
 *       engine doesn't count as an attempt (ADR 0012), until the delivery has been held back for
 *       {@code max-age}: then it is dead-lettered instead (ADR 0024);</li>
 *   <li>insert a {@code delivery_attempt} row on its own, so a crash mid-call still leaves a trace;</li>
 *   <li>sign and POST, with no transaction open;</li>
 *   <li>return the result with a completion hook that finishes the attempt row, sets {@code delivery.status}
 *       and updates the circuit, all inside the engine's fenced transaction. So neither the delivery log nor the
 *       circuit can disagree with what the engine recorded.</li>
 * </ol>
 * Any non-2xx response or network error is retried until attempts run out (ADR 0005).
 *
 * <p>{@code steadyflow.delivery.duration} times every HTTP call, tagged with its {@link Outcome} (ADR 0026). It
 * counts calls made, so a call whose result the engine later discards, because the lease was lost, still counts.
 */
public class DeliveryStep implements StepHandler {

    public static final String DURATION = "steadyflow.delivery.duration";

    /** The {@code outcome} tag of {@link #DURATION}. */
    public enum Outcome {
        /** A 2xx response. */
        SUCCESS,
        /** Any other response. */
        HTTP_ERROR,
        /** No response within the connect or request timeout. */
        TIMEOUT,
        /** No response: the connection was refused, reset or broken. */
        NETWORK_ERROR,
        /** The engine interrupted the call: step timeout, lost lease or shutdown. */
        INTERRUPTED;

        String tag() {
            return name().toLowerCase();
        }
    }

    private static final Log log = LogFactory.getLog(DeliveryStep.class);

    private final DeliveryRepository deliveries;
    private final EndpointRepository endpoints;
    private final WebhookSender sender;
    private final CircuitBreaker circuit;
    private final Bulkhead bulkhead;
    private final OutboundPolicy policy;
    private final DeliveryProperties settings;
    private final Clock clock;
    private final Map<Outcome, Timer> durations = new EnumMap<>(Outcome.class);

    public DeliveryStep(DeliveryRepository deliveries, EndpointRepository endpoints, WebhookSender sender,
                        CircuitBreaker circuit, Bulkhead bulkhead, OutboundPolicy policy, DeliveryProperties settings,
                        Clock clock, MeterRegistry registry) {
        this.deliveries = deliveries;
        this.endpoints = endpoints;
        this.sender = sender;
        this.circuit = circuit;
        this.bulkhead = bulkhead;
        this.policy = policy;
        this.settings = settings;
        this.clock = clock;
        for (Outcome outcome : Outcome.values()) {
            durations.put(outcome, Timer.builder(DURATION).tag("outcome", outcome.tag())
                    .description("Outbound webhook calls by outcome; one per request sent").register(registry));
        }
    }

    @Override
    public StepResult execute(StepContext context) {
        UUID deliveryId = DeliveryInput.parse(context.input());
        Optional<DeliveryRepository.Target> loaded = deliveries.loadTarget(deliveryId);
        if (loaded.isEmpty()) {
            // Ingest writes the delivery in the same transaction as the workflow, so this means corrupted data.
            return StepResult.fail("delivery " + deliveryId + " not found");
        }
        DeliveryRepository.Target target = loaded.get();
        if (target.endpointDeleted() || !target.endpointEnabled()) {
            String reason = target.endpointDeleted() ? "endpoint deleted" : "endpoint disabled";
            log.warn("delivery not sent: " + reason + " " + ids(target, context));
            return StepResult.fail(reason).withHook(statusOnly(target, context));
        }
        List<byte[]> keys = endpoints.currentSecretKeys(target.endpointId());
        if (keys.isEmpty()) {
            log.error("delivery not sent: endpoint has no current signing secret " + ids(target, context));
            return StepResult.fail("endpoint has no current signing secret").withHook(statusOnly(target, context));
        }

        // Before the bulkhead and circuit, so a refused destination never takes a slot or claims the probe.
        // A host that doesn't resolve is left to the HTTP client, which fails, logs the attempt and retries.
        if (policy.check(URI.create(target.url())) instanceof OutboundPolicy.Verdict.Refused refused) {
            String error = "destination not allowed: " + refused.reason();
            log.warn("delivery not sent: " + error + " " + ids(target, context));
            return StepResult.fail(error).withHook(statusOnly(target, context));
        }

        // Take the slot before asking the circuit, so a worker that claims the probe can always send it.
        Optional<Bulkhead.Permit> slot = bulkhead.tryAcquire(target.endpointId());
        if (slot.isEmpty()) {
            return holdBack(target, context, bulkhead.retryAt(target.dbNow()), "bulkhead full");
        }
        try (Bulkhead.Permit held = slot.get()) {
            CircuitBreaker.Permission permission = circuit.before(target.endpointId(), ids(target, context));
            if (permission instanceof CircuitBreaker.Permission.Defer defer) {
                return holdBack(target, context, defer.until(), defer.reason());
            }
            // A Call, possibly as the probe: it is always sent, however old the delivery is.
            return send(target, context, keys, (CircuitBreaker.Permission.Call) permission);
        }
    }

    /**
     * Defer the delivery to {@code wanted}, but not past its max-age deadline. Once held back that long, fail it,
     * so the engine dead-letters it instead of deferring it forever (ADR 0024). Nothing was sent, so no attempt
     * row is written; the reason is kept as the step's error.
     */
    private StepResult holdBack(DeliveryRepository.Target target, StepContext context, Instant wanted, String reason) {
        return switch (HoldLimit.decide(target.heldFrom(), target.dbNow(), settings.maxAge(), wanted)) {
            case HoldLimit.DeferUntil defer -> {
                log.info("delivery deferred: " + reason + ", until " + defer.until() + " " + ids(target, context));
                yield StepResult.defer(defer.until());
            }
            case HoldLimit.Expired expired -> {
                String error = "held back longer than max-age " + settings.maxAge() + ": " + reason;
                log.warn("delivery not sent: " + error + " " + ids(target, context));
                yield StepResult.fail(error).withHook(statusOnly(target, context));
            }
        };
    }

    private StepResult send(DeliveryRepository.Target target, StepContext context, List<byte[]> keys,
                            CircuitBreaker.Permission.Call call) {
        long attemptId = deliveries.startAttempt(target.deliveryId(), context.attempt());
        String webhookId = target.eventId().toString();
        long timestamp = clock.instant().getEpochSecond();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "application/json");
        headers.put("webhook-id", webhookId);
        headers.put("webhook-timestamp", Long.toString(timestamp));
        headers.put("webhook-signature", WebhookSigner.signatureHeader(webhookId, timestamp, target.payload(), keys));

        long started = System.nanoTime();
        try {
            WebhookSender.Response response = sender.post(URI.create(target.url()), headers, target.payload());
            int ms = elapsedMs(started);
            timed(response.isSuccess() ? Outcome.SUCCESS : Outcome.HTTP_ERROR, started);
            CompletionHook hook = finish(target, context, call, attemptId, ms, response.status(), null, response.snippet());
            if (response.isSuccess()) {
                log.info("delivery attempt succeeded: status=" + response.status() + " ms=" + ms + " " + ids(target, context));
                return StepResult.completed(null).withHook(hook);
            }
            log.warn("delivery attempt failed: status=" + response.status() + " ms=" + ms + " " + ids(target, context));
            return StepResult.retry("HTTP " + response.status()).withHook(hook);
        } catch (IOException e) {
            // Connect failures, timeouts (HttpTimeoutException is an IOException) and broken connections.
            int ms = elapsedMs(started);
            timed(e instanceof HttpTimeoutException ? Outcome.TIMEOUT : Outcome.NETWORK_ERROR, started);
            String error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            log.warn("delivery attempt failed: error=" + error + " ms=" + ms + " " + ids(target, context));
            return StepResult.retry(error).withHook(finish(target, context, call, attemptId, ms, null, error, null));
        } catch (InterruptedException e) {
            // The engine interrupts a step that overran its execution timeout, lost its lease, or is being
            // returned on shutdown. Only after a timeout is the result recorded (ADR 0023): the hook then
            // finishes the attempt row and sets the status, so the delivery log matches the engine.
            Thread.currentThread().interrupt();
            int ms = elapsedMs(started);
            timed(Outcome.INTERRUPTED, started);
            String error = "step execution timeout";
            return StepResult.retry(error).withHook(finish(target, context, call, attemptId, ms, null, error, null));
        }
    }

    /**
     * The engine dead-lettered without a result: every attempt's worker died or lost its lease (S-11), the last
     * attempt timed out without returning within the interrupt grace (ADR 0023), or it threw, for example on a
     * database error while loading the delivery (ADR 0033).
     */
    @Override
    public void onAttemptsExhaustedWithoutResult(StepContext context) {
        UUID deliveryId = DeliveryInput.parse(context.input());
        deliveries.setStatus(deliveryId, DeliveryStatus.DEAD_LETTERED);
        log.warn("delivery dead-lettered, no attempt reported back: delivery=" + deliveryId
                + " workflow=" + context.workflowId() + " attempt=" + context.attempt());
    }

    private CompletionHook finish(DeliveryRepository.Target target, StepContext context, CircuitBreaker.Permission.Call call,
                                  long attemptId, int ms, Integer httpStatus, String error, String snippet) {
        return decision -> {
            deliveries.finishAttempt(attemptId, ms, httpStatus, error, snippet);
            circuit.record(target.endpointId(), call, httpStatus, ids(target, context));
            DeliveryStatus status = DeliveryStatus.after(decision);
            deliveries.setStatus(target.deliveryId(), status);
            log.info("delivery status " + status + " " + ids(target, context));
        };
    }

    private CompletionHook statusOnly(DeliveryRepository.Target target, StepContext context) {
        return decision -> {
            DeliveryStatus status = DeliveryStatus.after(decision);
            deliveries.setStatus(target.deliveryId(), status);
            log.info("delivery status " + status + " " + ids(target, context));
        };
    }

    private static String ids(DeliveryRepository.Target target, StepContext context) {
        return "tenant=" + target.tenantId() + " event=" + target.eventId() + " endpoint=" + target.endpointId()
                + " delivery=" + target.deliveryId() + " workflow=" + context.workflowId() + " attempt=" + context.attempt();
    }

    private void timed(Outcome outcome, long startedNanos) {
        durations.get(outcome).record(Duration.ofNanos(System.nanoTime() - startedNanos));
    }

    private static int elapsedMs(long startedNanos) {
        return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - startedNanos) / 1_000_000);
    }
}
