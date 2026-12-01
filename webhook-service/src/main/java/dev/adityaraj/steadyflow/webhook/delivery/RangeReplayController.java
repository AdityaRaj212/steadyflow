package dev.adityaraj.steadyflow.webhook.delivery;

import java.time.Instant;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeyFilter;
import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Range replay of an endpoint's deliveries (F-12, ADR 0029), and reading its progress. */
@RestController
@RequestMapping("/v1/endpoints/{endpointId}")
@ConditionalOnRole(Role.API)
public class RangeReplayController {

    record RangeReplayResponse(UUID id, UUID endpointId, DeliveryStatus status, Instant from, Instant to,
                               RangeReplayRepository.State state, int replayed, int skipped, Instant createdAt,
                               Instant finishedAt) {
        static RangeReplayResponse of(RangeReplayRepository.RangeReplayRow row) {
            return new RangeReplayResponse(row.id(), row.endpointId(), row.status(), row.from(), row.to(), row.state(),
                    row.replayed(), row.skipped(), row.createdAt(), row.finishedAt());
        }
    }

    private final RangeReplayService service;
    private final RangeReplayRepository jobs;

    RangeReplayController(RangeReplayService service, RangeReplayRepository jobs) {
        this.service = service;
        this.jobs = jobs;
    }

    /** 202: the job is recorded and RUNNING; its batches run in the background. */
    @PostMapping("/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    RangeReplayResponse replay(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID endpointId,
                               @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                               @RequestBody(required = false) RangeReplayService.Request request) {
        return RangeReplayResponse.of(service.start(tenantId, endpointId, idempotencyKey, request));
    }

    @GetMapping("/replays/{id}")
    RangeReplayResponse get(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID endpointId,
                            @PathVariable UUID id) {
        return RangeReplayResponse.of(jobs.find(tenantId, endpointId, id)
                .orElseThrow(() -> new NotFoundException("range replay")));
    }
}
