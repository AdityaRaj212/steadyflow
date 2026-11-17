package dev.adityaraj.steadyflow.webhook.event;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.api.ConflictException;
import dev.adityaraj.steadyflow.webhook.delivery.DeliveryConfig;
import dev.adityaraj.steadyflow.webhook.delivery.DeliveryInput;
import dev.adityaraj.steadyflow.webhook.delivery.DeliveryRepository;
import dev.adityaraj.steadyflow.webhook.endpoint.EndpointRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code POST /v1/events} (F-16, ADR 0009). The event, one delivery per subscribed endpoint, their
 * workflow runs and first tasks all commit in one transaction: the engine's task table is the outbox,
 * so there is no moment where an accepted event exists without its deliveries being scheduled.
 */
@Service
public class IngestService {

    /** {@code created} is false when the key was already used with the same request. */
    public record Result(UUID eventId, boolean created, int deliveries) {
    }

    private static final Log log = LogFactory.getLog(IngestService.class);
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;

    private final EventRepository events;
    private final EndpointRepository endpoints;
    private final DeliveryRepository deliveries;
    private final WorkflowEngine engine;
    private final ObjectReader strictJson;

    public IngestService(EventRepository events, EndpointRepository endpoints, DeliveryRepository deliveries,
                         WorkflowEngine engine, JsonMapper json) {
        this.events = events;
        this.endpoints = endpoints;
        this.deliveries = deliveries;
        this.engine = engine;
        // Reject "{} trailing-garbage" too: the body must be exactly one JSON document.
        this.strictJson = json.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Transactional
    public Result ingest(UUID tenantId, String idempotencyKey, String eventType, byte[] payload) {
        validate(idempotencyKey, eventType, payload);
        byte[] requestHash = requestHash(eventType, payload);
        UUID eventId = UUID.randomUUID();

        if (!events.insertIfAbsent(eventId, tenantId, eventType, payload, idempotencyKey, requestHash)) {
            EventRepository.EventRow existing = events.findByKey(tenantId, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("idempotency conflict but no event for tenant "
                            + tenantId));
            if (!MessageDigest.isEqual(existing.requestHash(), requestHash)) {
                throw new ConflictException("Idempotency-Key was already used with a different request");
            }
            int count = deliveries.forEvent(tenantId, existing.id()).size();
            log.debug("event ingest repeated: tenant=" + tenantId + " event=" + existing.id());
            return new Result(existing.id(), false, count);
        }

        List<UUID> subscribed = endpoints.subscribedTo(tenantId, eventType);
        for (UUID endpointId : subscribed) {
            UUID deliveryId = UUID.randomUUID();
            // Joins this transaction (PROPAGATION_REQUIRED), so the run and its first task commit with the event.
            WorkflowEngine.StartResult run = engine.start(DeliveryConfig.WORKFLOW_TYPE,
                    "delivery:" + eventId + ":" + endpointId, tenantId.toString(), DeliveryInput.json(deliveryId));
            deliveries.insert(deliveryId, eventId, endpointId, tenantId, run.workflowId());
        }
        log.info("event accepted: tenant=" + tenantId + " event=" + eventId + " type=" + eventType
                + " deliveries=" + subscribed.size());
        return new Result(eventId, true, subscribed.size());
    }

    private void validate(String idempotencyKey, String eventType, byte[] payload) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH
                || !idempotencyKey.chars().allMatch(c -> c >= 0x21 && c <= 0x7e)) {
            throw new BadRequestException("Idempotency-Key header is required: 1 to " + MAX_IDEMPOTENCY_KEY_LENGTH
                    + " printable ASCII characters");
        }
        if (!EventType.isValid(eventType)) {
            throw new BadRequestException("Event-Type header is required: lowercase letters, digits, '.', '_' and '-',"
                    + " up to 64 characters");
        }
        if (payload.length == 0) {
            throw new BadRequestException("request body must be a JSON document");
        }
        try {
            strictJson.readTree(payload);
        } catch (JacksonException e) {
            throw new BadRequestException("request body must be a JSON document");
        }
    }

    /** Covers the event type and the exact body bytes; a 0 byte separates them (event types can't contain one). */
    static byte[] requestHash(String eventType, byte[] payload) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(eventType.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            return digest.digest(payload);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required on every Java platform", e);
        }
    }
}
