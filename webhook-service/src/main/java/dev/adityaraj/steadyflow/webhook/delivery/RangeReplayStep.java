package dev.adityaraj.steadyflow.webhook.delivery;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.CompletionHook;
import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The {@value #WORKFLOW_TYPE} workflow (F-12, ADR 0029): one step that replays one batch of a range replay per
 * execution, and defers while batches come back full, as retention does (ADR 0027).
 */
public class RangeReplayStep implements StepHandler {

    public static final String WORKFLOW_TYPE = "webhook.range-replay";

    private static final Log log = LogFactory.getLog(RangeReplayStep.class);
    private static final Pattern RANGE_REPLAY_ID = Pattern.compile("\"range_replay_id\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"");

    /** One committed batch. {@code full} means there may be more; {@code dbNow} is its transaction's clock. */
    record Batch(boolean full, Instant dbNow) {
    }

    private final RangeReplayRepository jobs;
    private final DeliveryRepository deliveries;
    private final Supplier<WorkflowEngine> engine;
    private final TransactionTemplate transaction;
    private final RangeReplayProperties settings;

    /**
     * {@code engine} is looked up when a batch first runs, not at construction: the engine's registry holds this
     * step's own workflow definition, so the two can't both be built first (ADR 0029).
     */
    public RangeReplayStep(RangeReplayRepository jobs, DeliveryRepository deliveries, Supplier<WorkflowEngine> engine,
                           TransactionTemplate transaction, RangeReplayProperties settings) {
        this.jobs = jobs;
        this.deliveries = deliveries;
        this.engine = engine;
        this.transaction = transaction;
        this.settings = settings;
    }

    public WorkflowDefinition definition(RetryPolicy retry, Duration executionTimeout) {
        return new WorkflowDefinition(WORKFLOW_TYPE, List.of(new StepDefinition("replay-batch", this, retry, executionTimeout)));
    }

    static String input(UUID rangeReplayId) {
        return "{\"range_replay_id\":\"" + rangeReplayId + "\"}";
    }

    static UUID parse(String json) {
        Matcher m = RANGE_REPLAY_ID.matcher(json == null ? "" : json);
        if (!m.find()) {
            throw new IllegalArgumentException("range replay workflow input has no range_replay_id: " + json);
        }
        return UUID.fromString(m.group(1));
    }

    @Override
    public StepResult execute(StepContext context) {
        UUID id = parse(context.input());
        Batch batch;
        try {
            batch = transaction.execute(status -> replayBatch(id, context.workflowId()));
        } catch (RuntimeException e) {
            // Thrown, it would still end FAILED once the engine gave up, through the no-result callback (ADR 0033).
            // Caught, the warning carries the replay's ID, and the hook marks the job FAILED in the same way.
            log.warn("range replay batch failed: rangeReplay=" + id + " workflow=" + context.workflowId()
                    + " attempt=" + context.attempt(), e);
            return StepResult.retry(e.getClass().getName() + ": " + e.getMessage())
                    .withHook(failIfDeadLettered(id, context));
        }
        if (batch.full()) {
            // From the database clock read in the batch's transaction, like every time the claim query compares.
            return settings.batchPause().isZero() ? StepResult.deferNow()
                    : StepResult.defer(batch.dbNow().plus(settings.batchPause()));
        }
        return StepResult.completed(null).withHook(decision -> {
            jobs.finish(id, RangeReplayRepository.State.COMPLETED);
            log.info("range replay completed: rangeReplay=" + id + " workflow=" + context.workflowId());
        });
    }

    @Override
    public void onAttemptsExhaustedWithoutResult(StepContext context) {
        UUID id = parse(context.input());
        jobs.finish(id, RangeReplayRepository.State.FAILED);
        log.warn("range replay failed, no attempt reported back: rangeReplay=" + id + " workflow=" + context.workflowId());
    }

    private CompletionHook failIfDeadLettered(UUID id, StepContext context) {
        return decision -> {
            if (decision == Decision.DEAD_LETTERED) {
                jobs.finish(id, RangeReplayRepository.State.FAILED);
                log.warn("range replay failed: rangeReplay=" + id + " workflow=" + context.workflowId());
            }
        };
    }

    /**
     * One transaction, with no network call. For each candidate, ADR 0028's order: the event {@code FOR KEY SHARE},
     * then the delivery {@code FOR UPDATE}, then the checks. The cursor moves in the same transaction, so a batch
     * that runs again after committing starts after it.
     */
    private Batch replayBatch(UUID id, UUID workflowId) {
        Optional<RangeReplayRepository.Job> locked = jobs.lock(id);
        if (locked.isEmpty()) {
            log.warn("range replay row is gone, nothing to do: rangeReplay=" + id + " workflow=" + workflowId);
            return new Batch(false, null);
        }
        RangeReplayRepository.Job job = locked.get();
        List<RangeReplayRepository.Candidate> candidates = jobs.candidates(job, settings.batchSize());
        int replayed = 0;
        int skipped = 0;
        for (RangeReplayRepository.Candidate candidate : candidates) {
            if (replayOne(job, candidate)) {
                replayed++;
            } else {
                skipped++;
            }
        }
        if (!candidates.isEmpty()) {
            jobs.advance(id, candidates.getLast(), replayed, skipped);
            log.info("range replay batch: tenant=" + job.tenantId() + " endpoint=" + job.endpointId()
                    + " rangeReplay=" + id + " workflow=" + workflowId + " replayed=" + replayed + " skipped=" + skipped);
        }
        return new Batch(candidates.size() == settings.batchSize(), job.dbNow());
    }

    /** Replays the candidate's latest delivery, or returns false if, once locked, it no longer qualifies. */
    private boolean replayOne(RangeReplayRepository.Job job, RangeReplayRepository.Candidate candidate) {
        if (!deliveries.lockEvent(candidate.eventId())) {
            return false;  // retention removed the event meanwhile
        }
        Optional<DeliveryRepository.ReplaySource> locked = deliveries.lockForReplay(candidate.latestId());
        if (locked.isEmpty()) {
            return false;
        }
        DeliveryRepository.ReplaySource source = locked.get();
        if (source.status() != job.status() || source.endpointDeleted() || !source.endpointEnabled()
                || !jobs.isStillLatest(candidate, job.endpointId())) {
            return false;  // requeued, replayed by someone else, or its endpoint was turned off meanwhile
        }
        UUID replayId = UUID.randomUUID();
        WorkflowEngine.StartResult run = engine.get().start(DeliveryConfig.WORKFLOW_TYPE,
                "replay:" + source.id() + ":range:" + job.id(), job.tenantId().toString(), DeliveryInput.json(replayId));
        if (!run.created()) {
            // Can't happen while the cursor commits with the replays; if it did, the replay already exists.
            log.warn("range replay found its replay already started: rangeReplay=" + job.id() + " delivery="
                    + source.id() + " workflow=" + run.workflowId());
            return false;
        }
        deliveries.insert(replayId, source.eventId(), source.endpointId(), job.tenantId(), run.workflowId(), source.id());
        log.debug("delivery replayed: tenant=" + job.tenantId() + " delivery=" + source.id() + " replay=" + replayId
                + " event=" + source.eventId() + " rangeReplay=" + job.id() + " workflow=" + run.workflowId());
        return true;
    }
}
