package dev.adityaraj.steadyflow.webhook.delivery;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.api.CompletionHook;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.webhook.endpoint.EndpointRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * The one step of a {@code webhook.delivery} workflow (design.md section 6.3):
 * <ol>
 *   <li>load the delivery, event, endpoint and current secrets (reads only);</li>
 *   <li>insert a {@code delivery_attempt} row on its own, so a crash mid-call still leaves a trace;</li>
 *   <li>sign and POST, with no transaction open;</li>
 *   <li>return the result with a completion hook that finishes the attempt row and sets {@code delivery.status}
 *       inside the engine's fenced transaction, so the delivery log can never disagree with the engine.</li>
 * </ol>
 * Any non-2xx response or network error is retried until attempts run out (ADR 0005).
 */
public class DeliveryStep implements StepHandler {

    private static final Log log = LogFactory.getLog(DeliveryStep.class);

    private final DeliveryRepository deliveries;
    private final EndpointRepository endpoints;
    private final WebhookSender sender;
    private final Clock clock;

    public DeliveryStep(DeliveryRepository deliveries, EndpointRepository endpoints, WebhookSender sender, Clock clock) {
        this.deliveries = deliveries;
        this.endpoints = endpoints;
        this.sender = sender;
        this.clock = clock;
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

        long attemptId = deliveries.startAttempt(deliveryId, context.attempt());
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
            CompletionHook hook = finish(target, context, attemptId, ms, response.status(), null, response.snippet());
            if (response.isSuccess()) {
                log.info("delivery attempt succeeded: status=" + response.status() + " ms=" + ms + " " + ids(target, context));
                return StepResult.completed(null).withHook(hook);
            }
            log.warn("delivery attempt failed: status=" + response.status() + " ms=" + ms + " " + ids(target, context));
            return StepResult.retry("HTTP " + response.status()).withHook(hook);
        } catch (IOException e) {
            // Connect failures, timeouts (HttpTimeoutException is an IOException) and broken connections.
            int ms = elapsedMs(started);
            String error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            log.warn("delivery attempt failed: error=" + error + " ms=" + ms + " " + ids(target, context));
            return StepResult.retry(error).withHook(finish(target, context, attemptId, ms, null, error, null));
        } catch (InterruptedException e) {
            // The engine interrupts a step that overran its execution timeout, lost its lease, or is being
            // returned on shutdown. Only after a timeout is the result recorded (ADR 0023): the hook then
            // finishes the attempt row and sets the status, so the delivery log matches the engine.
            Thread.currentThread().interrupt();
            int ms = elapsedMs(started);
            String error = "step execution timeout";
            return StepResult.retry(error).withHook(finish(target, context, attemptId, ms, null, error, null));
        }
    }

    /**
     * The engine dead-lettered without a result: every attempt's worker died or lost its lease (S-11), or the
     * last attempt timed out without returning within the interrupt grace (ADR 0023).
     */
    @Override
    public void onAttemptsExhaustedWithoutResult(StepContext context) {
        UUID deliveryId = DeliveryInput.parse(context.input());
        deliveries.setStatus(deliveryId, DeliveryStatus.DEAD_LETTERED);
        log.warn("delivery dead-lettered, no attempt reported back: delivery=" + deliveryId
                + " workflow=" + context.workflowId() + " attempt=" + context.attempt());
    }

    private CompletionHook finish(DeliveryRepository.Target target, StepContext context, long attemptId, int ms,
                                  Integer httpStatus, String error, String snippet) {
        return decision -> {
            deliveries.finishAttempt(attemptId, ms, httpStatus, error, snippet);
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

    private static int elapsedMs(long startedNanos) {
        return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - startedNanos) / 1_000_000);
    }
}
