package dev.adityaraj.steadyflow.webhook.event;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeyFilter;
import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import dev.adityaraj.steadyflow.webhook.delivery.DeliveryLogController.DeliveryResponse;
import dev.adityaraj.steadyflow.webhook.delivery.DeliveryRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code /v1/events}: ingest (F-16) and per-event delivery status (F-18). */
@RestController
@RequestMapping("/v1/events")
@ConditionalOnRole(Role.API)
class EventController {

    record AcceptedResponse(UUID eventId, int deliveries) {
    }

    record EventResponse(UUID id, String eventType, String idempotencyKey, int payloadBytes, Instant createdAt) {
    }

    private final IngestService ingest;
    private final EventRepository events;
    private final DeliveryRepository deliveries;
    private final IngestProperties settings;

    EventController(IngestService ingest, EventRepository events, DeliveryRepository deliveries,
                    IngestProperties settings) {
        this.ingest = ingest;
        this.events = events;
        this.deliveries = deliveries;
        this.settings = settings;
    }

    /**
     * The body is taken as raw bytes, not bound to an object: receivers get, and signatures cover, exactly
     * what the tenant sent. 202 is returned only after the transaction commits.
     */
    @PostMapping
    ResponseEntity<AcceptedResponse> ingest(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId,
                                            @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                            @RequestHeader(name = "Event-Type", required = false) String eventType,
                                            HttpServletRequest request) throws IOException {
        byte[] payload = BoundedBody.read(request.getInputStream(), request.getContentLengthLong(),
                settings.maxPayloadBytes());
        IngestService.Result result = ingest.ingest(tenantId, key, eventType, payload);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(new AcceptedResponse(result.eventId(), result.deliveries()));
    }

    @GetMapping("/{id}")
    EventResponse get(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id) {
        EventRepository.EventRow row = events.find(tenantId, id).orElseThrow(() -> new NotFoundException("event"));
        return new EventResponse(row.id(), row.eventType(), row.idempotencyKey(), row.payloadBytes(), row.createdAt());
    }

    @GetMapping("/{id}/deliveries")
    List<DeliveryResponse> deliveries(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id) {
        events.find(tenantId, id).orElseThrow(() -> new NotFoundException("event"));
        return deliveries.forEvent(tenantId, id).stream().map(DeliveryResponse::of).toList();
    }
}
