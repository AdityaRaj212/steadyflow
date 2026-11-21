package dev.adityaraj.steadyflow.webhook.delivery;

import java.util.UUID;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.webhook.api.ConflictException;
import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Requeues a tenant's dead-lettered delivery (F-5) through the engine's dead-letter queue. */
@Service
public class RequeueService {

    private static final Log log = LogFactory.getLog(RequeueService.class);

    private final DeliveryRepository deliveries;
    private final WorkflowEngine engine;

    public RequeueService(DeliveryRepository deliveries, WorkflowEngine engine) {
        this.deliveries = deliveries;
        this.engine = engine;
    }

    /**
     * The engine's requeue joins this transaction, so the run going back to RUNNING and the delivery going
     * back to PENDING commit together. Requeueing twice gives 409 the second time: the run is no longer
     * dead-lettered. Requeue also restarts the delivery's max-age (ADR 0024), or a delivery dead-lettered for
     * being held back too long would be given up again at its first claim.
     */
    @Transactional
    public DeliveryRepository.DeliveryRow requeue(UUID tenantId, UUID deliveryId) {
        UUID workflowId = deliveries.workflowId(tenantId, deliveryId).orElseThrow(() -> new NotFoundException("delivery"));
        switch (engine.requeue(workflowId)) {
            case REQUEUED -> {
                deliveries.markRequeued(deliveryId);
                log.info("delivery requeued: tenant=" + tenantId + " delivery=" + deliveryId + " workflow=" + workflowId);
            }
            case NOT_DEAD_LETTERED -> throw new ConflictException("only a DEAD_LETTERED delivery can be requeued");
            // Ingest writes the delivery and its run in one transaction, so this means corrupted data.
            case NOT_FOUND -> throw new IllegalStateException("delivery " + deliveryId + " refers to missing workflow " + workflowId);
        }
        return deliveries.find(tenantId, deliveryId).orElseThrow();
    }
}
