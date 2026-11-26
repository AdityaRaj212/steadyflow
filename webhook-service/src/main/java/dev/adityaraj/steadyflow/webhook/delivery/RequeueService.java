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
     *
     * <p>Retention (ADR 0027) can remove a dead-lettered delivery, or its engine run, while this runs. Either way
     * the answer is 409 and the transaction rolls back, so the run is never requeued without its delivery.
     */
    @Transactional
    public DeliveryRepository.DeliveryRow requeue(UUID tenantId, UUID deliveryId) {
        UUID workflowId = deliveries.workflowId(tenantId, deliveryId).orElseThrow(() -> new NotFoundException("delivery"));
        switch (engine.requeue(workflowId)) {
            case REQUEUED -> {
                if (!deliveries.markRequeued(deliveryId)) {
                    throw new ConflictException("this delivery is past its retention window and was removed");
                }
                log.info("delivery requeued: tenant=" + tenantId + " delivery=" + deliveryId + " workflow=" + workflowId);
            }
            case NOT_DEAD_LETTERED -> throw new ConflictException("only a DEAD_LETTERED delivery can be requeued");
            // Both modules delete with the same windows, but in separate runs, so for a moment the run can be
            // gone while the delivery remains.
            case NOT_FOUND -> throw new ConflictException("this delivery is past its retention window and is being removed");
        }
        return deliveries.find(tenantId, deliveryId).orElseThrow();
    }
}
