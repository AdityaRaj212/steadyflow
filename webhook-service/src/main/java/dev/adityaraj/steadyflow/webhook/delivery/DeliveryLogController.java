package dev.adityaraj.steadyflow.webhook.delivery;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeyFilter;
import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The delivery log (F-18): deliveries by endpoint, status and time, and each delivery's attempts. Also the two
 * actions on a delivery: requeueing it from the dead-letter queue (F-5), and replaying it (F-12).
 */
@RestController
@RequestMapping("/v1/deliveries")
@ConditionalOnRole(Role.API)
public class DeliveryLogController {

    /** {@code replayOf} is the delivery this one replays (ADR 0028), or null. */
    public record DeliveryResponse(UUID id, UUID eventId, UUID endpointId, DeliveryStatus status, UUID replayOf,
                                   Instant createdAt, Instant updatedAt) {
        public static DeliveryResponse of(DeliveryRepository.DeliveryRow row) {
            return new DeliveryResponse(row.id(), row.eventId(), row.endpointId(), row.status(), row.replayOf(),
                    row.createdAt(), row.updatedAt());
        }
    }

    /** {@code finished} is false while the outcome is unknown: in flight, or its worker died (S-8). */
    record AttemptResponse(int attemptNo, Instant startedAt, boolean finished, Integer durationMs, Integer httpStatus,
                           String error, String responseSnippet) {
    }

    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 500;

    private final DeliveryRepository deliveries;
    private final RequeueService requeue;
    private final ReplayService replay;

    DeliveryLogController(DeliveryRepository deliveries, RequeueService requeue, ReplayService replay) {
        this.deliveries = deliveries;
        this.requeue = requeue;
        this.replay = replay;
    }

    @GetMapping
    List<DeliveryResponse> search(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId,
                                  @RequestParam(name = "endpoint_id", required = false) UUID endpointId,
                                  @RequestParam(required = false) DeliveryStatus status,
                                  @RequestParam(required = false) Instant from,
                                  @RequestParam(required = false) Instant to,
                                  @RequestParam(defaultValue = "" + DEFAULT_LIMIT) int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BadRequestException("limit must be between 1 and " + MAX_LIMIT);
        }
        return deliveries.search(tenantId, new DeliveryRepository.Filter(endpointId, status, from, to, limit))
                .stream().map(DeliveryResponse::of).toList();
    }

    @GetMapping("/{id}")
    DeliveryResponse get(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id) {
        return DeliveryResponse.of(deliveries.find(tenantId, id).orElseThrow(() -> new NotFoundException("delivery")));
    }

    @GetMapping("/{id}/attempts")
    List<AttemptResponse> attempts(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id) {
        deliveries.find(tenantId, id).orElseThrow(() -> new NotFoundException("delivery"));
        return deliveries.attempts(id).stream()
                .map(a -> new AttemptResponse(a.attemptNo(), a.startedAt(), a.durationMs() != null, a.durationMs(),
                        a.httpStatus(), a.error(), a.responseSnippet()))
                .toList();
    }

    /** 202: the delivery is PENDING again and a worker will pick it up; its outcome comes later. */
    @PostMapping("/{id}/requeue")
    @ResponseStatus(HttpStatus.ACCEPTED)
    DeliveryResponse requeue(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id) {
        return DeliveryResponse.of(requeue.requeue(tenantId, id));
    }

    /**
     * 202: a new delivery of the same event, PENDING; its outcome comes later (F-12, ADR 0028). A repeat with the
     * same {@code Idempotency-Key} returns the same replay.
     */
    @PostMapping("/{id}/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    DeliveryResponse replay(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id,
                            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return DeliveryResponse.of(replay.replay(tenantId, id, idempotencyKey));
    }
}
