package dev.adityaraj.steadyflow.webhook.delivery;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.api.ConflictException;
import dev.adityaraj.steadyflow.webhook.api.IdempotencyKeys;
import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Starts a range replay (F-12, ADR 0029): records the request and starts the {@code webhook.range-replay} run that
 * replays it in batches. The request itself replays nothing.
 */
@Service
public class RangeReplayService {

    /** What to replay. {@code status} null means DEAD_LETTERED. */
    public record Request(Instant from, Instant to, DeliveryStatus status) {
    }

    private static final Log log = LogFactory.getLog(RangeReplayService.class);

    private final RangeReplayRepository jobs;
    private final WorkflowEngine engine;

    public RangeReplayService(RangeReplayRepository jobs, WorkflowEngine engine) {
        this.jobs = jobs;
        this.engine = engine;
    }

    /**
     * One short transaction. The row and its engine run commit together, so a run never exists without its row.
     * A repeat with the same key returns the job that exists, even if the endpoint was disabled since.
     */
    @Transactional
    public RangeReplayRepository.RangeReplayRow start(UUID tenantId, UUID endpointId, String idempotencyKey,
                                                      Request request) {
        IdempotencyKeys.require(idempotencyKey);
        Request wanted = validate(request);
        boolean enabled = jobs.endpointEnabled(tenantId, endpointId).orElseThrow(() -> new NotFoundException("endpoint"));

        UUID id = UUID.randomUUID();
        if (!jobs.insert(id, tenantId, endpointId, idempotencyKey, wanted.status(), wanted.from(), wanted.to())) {
            RangeReplayRepository.RangeReplayRow existing = jobs.findByKey(tenantId, endpointId, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("range replay key conflicted but no row was found"));
            if (!existing.from().equals(wanted.from()) || !existing.to().equals(wanted.to())
                    || existing.status() != wanted.status()) {
                throw new ConflictException("Idempotency-Key was already used with a different request");
            }
            log.debug("range replay repeated: tenant=" + tenantId + " endpoint=" + endpointId + " rangeReplay=" + existing.id());
            return existing;
        }
        if (!enabled) {
            throw new ConflictException("the endpoint is disabled, so its replays would fail at once");
        }
        WorkflowEngine.StartResult run = engine.start(RangeReplayStep.WORKFLOW_TYPE, "range-replay:" + id,
                tenantId.toString(), RangeReplayStep.input(id));
        jobs.setWorkflow(id, run.workflowId());
        log.info("range replay started: tenant=" + tenantId + " endpoint=" + endpointId + " rangeReplay=" + id
                + " status=" + wanted.status() + " from=" + wanted.from() + " to=" + wanted.to()
                + " workflow=" + run.workflowId());
        return jobs.find(tenantId, endpointId, id).orElseThrow();
    }

    /**
     * Checks the request and fills the default status. Times are cut to microseconds, PostgreSQL's precision, so a
     * repeat compares equal to what was stored.
     */
    static Request validate(Request request) {
        if (request == null || request.from() == null || request.to() == null) {
            throw new BadRequestException("from and to are required");
        }
        Instant from = request.from().truncatedTo(ChronoUnit.MICROS);
        Instant to = request.to().truncatedTo(ChronoUnit.MICROS);
        if (!from.isBefore(to)) {
            throw new BadRequestException("from must be before to");
        }
        DeliveryStatus status = Objects.requireNonNullElse(request.status(), DeliveryStatus.DEAD_LETTERED);
        if (status != DeliveryStatus.DELIVERED && status != DeliveryStatus.DEAD_LETTERED) {
            throw new BadRequestException("status must be DELIVERED or DEAD_LETTERED");
        }
        return new Request(from, to, status);
    }
}
