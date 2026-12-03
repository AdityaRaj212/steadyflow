package dev.adityaraj.steadyflow.engine;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;

/**
 * The engine's meters (design.md section 9, ADR 0026), named and registered in one place.
 *
 * <p>A result is counted only after the transaction that recorded it committed: the callers count after
 * {@code TransactionTemplate.execute} returns, never inside it. So a result that was rolled back, for example
 * because the lease was lost, is never counted. The price is a commit whose acknowledgement was lost (S-8): it
 * committed, but the engine saw an error, so the result goes uncounted and the retry is counted as a lost lease.
 */
public final class EngineMetrics {

    public static final String CLAIMED = "steadyflow.tasks.claimed";
    public static final String COMPLETED = "steadyflow.tasks.completed";
    public static final String RETRIED = "steadyflow.tasks.retried";
    public static final String DEFERRED = "steadyflow.tasks.deferred";
    public static final String DEAD_LETTERED = "steadyflow.tasks.dead_lettered";
    public static final String COMPENSATING = "steadyflow.tasks.compensating";
    public static final String COMPENSATED = "steadyflow.tasks.compensated";
    public static final String LEASE_EXPIRED = "steadyflow.tasks.lease_expired";
    public static final String LEASE_LOST = "steadyflow.tasks.lease_lost";
    public static final String LATENESS = "steadyflow.timer.lateness";
    public static final String OLDEST_DUE_AGE = "steadyflow.queue.oldest_due_age";
    public static final String DLQ_SIZE = "steadyflow.dlq.size";
    public static final String RETENTION_DELETED = "steadyflow.retention.deleted";
    public static final String CLAIM_SIZE = "steadyflow.claim.size";

    /** The two statements of a fair claim (ADR 0031): the {@code pass} tag of {@link #CLAIM_SIZE}. */
    public enum ClaimPass {
        /** An even share of the free slots for each partition with due work. */
        FAIR,
        /** The slots the fair pass left, oldest first. */
        FILL;

        String tag() {
            return name().toLowerCase();
        }
    }

    /** Where a worker found out that its lease was gone: the {@code stage} tag of {@link #LEASE_LOST}. */
    public enum LeaseLostStage {
        /** Before the handler ran (T2). */
        START,
        /** While the handler ran: a heartbeat found the token moved. */
        RUNNING,
        /** The fence rejected the result (T3): a stale write. */
        RECORD,
        /** On shutdown, the task could not be given back. */
        RETURN;

        String tag() {
            return name().toLowerCase();
        }
    }

    private final MeterRegistry registry;
    private final Counter claimed;
    private final Counter leaseExpired;
    private final Timer lateness;
    private final Map<Decision, Counter> decisions = new EnumMap<>(Decision.class);
    private final Map<LeaseLostStage, Counter> leaseLost = new EnumMap<>(LeaseLostStage.class);
    private final Map<ClaimPass, DistributionSummary> claimSizes = new EnumMap<>(ClaimPass.class);
    // NaN until the first refresh, and again after a failed one, so a stale value is never shown as current.
    private volatile double oldestDueSeconds = Double.NaN;
    private volatile double deadLettered = Double.NaN;

    public EngineMetrics(MeterRegistry registry) {
        this.registry = registry;
        claimed = Counter.builder(CLAIMED).description("Tasks claimed by this worker").register(registry);
        leaseExpired = Counter.builder(LEASE_EXPIRED)
                .description("Claims that took over a task whose earlier lease expired: crash and stall recoveries")
                .register(registry);
        lateness = Timer.builder(LATENESS)
                .description("How long a task had been due when it was claimed, by the database clock")
                .register(registry);
        decisions.put(Decision.COMPLETED, Counter.builder(COMPLETED)
                .description("Step results recorded as completed").register(registry));
        decisions.put(Decision.RETRY_SCHEDULED, Counter.builder(RETRIED)
                .description("Step results recorded as a retry").register(registry));
        decisions.put(Decision.DEFERRED, Counter.builder(DEFERRED)
                .description("Steps deferred without counting an attempt").register(registry));
        decisions.put(Decision.DEAD_LETTERED, Counter.builder(DEAD_LETTERED)
                .description("Steps dead-lettered").register(registry));
        decisions.put(Decision.COMPENSATING, Counter.builder(COMPENSATING)
                .description("Steps that failed permanently and started their workflow's compensation").register(registry));
        decisions.put(Decision.COMPENSATED, Counter.builder(COMPENSATED)
                .description("Compensations recorded as completed").register(registry));
        for (LeaseLostStage stage : LeaseLostStage.values()) {
            leaseLost.put(stage, Counter.builder(LEASE_LOST).tag("stage", stage.tag())
                    .description("Times this worker found its lease gone; its result, if any, was discarded")
                    .register(registry));
        }
        for (ClaimPass pass : ClaimPass.values()) {
            claimSizes.put(pass, DistributionSummary.builder(CLAIM_SIZE).tag("pass", pass.tag())
                    .description("Tasks claimed per claim statement, by pass: the count is the number of statements")
                    .register(registry));
        }
        TimeGauge.builder(OLDEST_DUE_AGE, this, TimeUnit.SECONDS, m -> m.oldestDueSeconds)
                .description("How long the most overdue unclaimed task has been due; NaN if unknown")
                .register(registry);
        Gauge.builder(DLQ_SIZE, this, m -> m.deadLettered)
                .description("Dead-lettered workflow runs; NaN if unknown")
                .register(registry);
    }

    /** A task was claimed. Called after the claim statement committed. */
    public void claimed(ClaimedTask task) {
        claimed.increment();
        lateness.record(task.overdue());
        if (task.tookOverLease()) {
            leaseExpired.increment();
        }
    }

    /** One pass of a claim returned {@code tasks} tasks, possibly none. Called after its statement committed. */
    public void claimPass(ClaimPass pass, int tasks) {
        claimSizes.get(pass).record(tasks);
    }

    /** A step's result was recorded. Called after its transaction committed. */
    public void recorded(Decision decision) {
        decisions.get(decision).increment();
    }

    public void leaseLost(LeaseLostStage stage) {
        leaseLost.get(stage).increment();
    }

    /**
     * Rows a retention batch deleted from {@code table} (tag {@code table}), counted after the batch committed.
     * Each module's retention passes its own table names; the set is small and fixed.
     */
    public void retentionDeleted(String table, long rows) {
        Counter.builder(RETENTION_DELETED).tag("table", table)
                .description("Rows deleted by retention, by table").register(registry).increment(rows);
    }

    /** New values for the queue gauges, from one refresh. */
    public void queue(Duration oldestDueAge, long deadLetteredRuns) {
        oldestDueSeconds = oldestDueAge.toNanos() / 1e9;
        deadLettered = deadLetteredRuns;
    }

    /** The last refresh failed: the gauges show NaN until one succeeds. */
    public void queueUnknown() {
        oldestDueSeconds = Double.NaN;
        deadLettered = Double.NaN;
    }
}
