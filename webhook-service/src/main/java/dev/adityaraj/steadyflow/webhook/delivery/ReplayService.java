package dev.adityaraj.steadyflow.webhook.delivery;

import java.util.UUID;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.webhook.api.ConflictException;
import dev.adityaraj.steadyflow.webhook.api.IdempotencyKeys;
import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Replays a tenant's finished delivery (F-12, ADR 0028): a new delivery of the same event to the same endpoint,
 * with its own engine run, so the receiver gets the same {@code webhook-id} again. Requeue differs: it resumes
 * the same dead-lettered run.
 */
@Service
public class ReplayService {

    private static final Log log = LogFactory.getLog(ReplayService.class);

    private final DeliveryRepository deliveries;
    private final WorkflowEngine engine;

    public ReplayService(DeliveryRepository deliveries, WorkflowEngine engine) {
        this.deliveries = deliveries;
        this.engine = engine;
    }

    /**
     * One transaction, with no network call. In order:
     * <ol>
     *   <li>lock the event {@code FOR KEY SHARE}, so retention can't delete it until this commits, and a deletion
     *       already under way is waited for and then seen;</li>
     *   <li>lock the delivery {@code FOR UPDATE}, so a requeue under way is waited for and its status is seen;</li>
     *   <li>start the engine run, keyed by the delivery and the request's key: a repeat finds the run that exists
     *       and returns its replay, whatever has happened to the original since;</li>
     *   <li>check the original is finished and its endpoint can receive, and insert the replay. A refusal throws,
     *       and the run started in step 3 rolls back with everything else.</li>
     * </ol>
     */
    @Transactional
    public DeliveryRepository.DeliveryRow replay(UUID tenantId, UUID deliveryId, String idempotencyKey) {
        IdempotencyKeys.require(idempotencyKey);
        UUID eventId = deliveries.eventId(tenantId, deliveryId).orElseThrow(() -> new NotFoundException("delivery"));
        if (!deliveries.lockEvent(eventId)) {
            throw new ConflictException("this delivery is past its retention window and was removed");
        }
        DeliveryRepository.ReplaySource source = deliveries.lockForReplay(deliveryId)
                .orElseThrow(() -> new ConflictException("this delivery is past its retention window and was removed"));

        UUID replayId = UUID.randomUUID();
        WorkflowEngine.StartResult run = engine.start(DeliveryConfig.WORKFLOW_TYPE,
                "replay:" + deliveryId + ":" + idempotencyKey, tenantId.toString(), DeliveryInput.json(replayId));
        if (!run.created()) {
            log.debug("replay repeated: tenant=" + tenantId + " delivery=" + deliveryId + " workflow=" + run.workflowId());
            return deliveries.findReplay(deliveryId, run.workflowId())
                    // Retention removes a replay and its run in separate clean-ups, so one can briefly outlive the other.
                    .orElseThrow(() -> new ConflictException("this replay is past its retention window and was removed"));
        }

        if (source.status() != DeliveryStatus.DELIVERED && source.status() != DeliveryStatus.DEAD_LETTERED) {
            throw new ConflictException("only a DELIVERED or DEAD_LETTERED delivery can be replayed; this one is "
                    + source.status());
        }
        if (source.endpointDeleted() || !source.endpointEnabled()) {
            throw new ConflictException("the endpoint is " + (source.endpointDeleted() ? "deleted" : "disabled")
                    + ", so a replay would fail at once");
        }
        deliveries.insert(replayId, source.eventId(), source.endpointId(), tenantId, run.workflowId(), deliveryId);
        log.info("delivery replayed: tenant=" + tenantId + " delivery=" + deliveryId + " replay=" + replayId
                + " event=" + source.eventId() + " workflow=" + run.workflowId());
        return deliveries.find(tenantId, replayId).orElseThrow();
    }
}
