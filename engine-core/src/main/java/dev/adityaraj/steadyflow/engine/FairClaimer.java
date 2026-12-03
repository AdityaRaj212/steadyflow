package dev.adityaraj.steadyflow.engine;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import dev.adityaraj.steadyflow.engine.EngineMetrics.ClaimPass;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository.FairPass;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * One worker's fair claim (F-14, ADR 0031): the free slots split evenly between the partitions with due work,
 * in rotation, then the slots left oldest first. A partition is an opaque key to the engine; the webhook service
 * uses the tenant.
 *
 * <p>The two passes are separate statements, each its own transaction, so neither holds locks while the other
 * runs. The fill pass runs only when the fair pass claimed something but not every free slot: a fair pass that
 * claims nothing means no partition had a due task (or the due ones were locked by another claim just then), so
 * an idle worker still sends one statement per poll.
 *
 * <p>The cursor is where the last fair pass ended and lives in memory: one claimer per worker, so workers don't
 * contend on a shared row, and a restarted worker starts the rotation from the beginning. Not thread-safe: a
 * worker claims from its poll loop only.
 */
public final class FairClaimer {

    private static final Log log = LogFactory.getLog(FairClaimer.class);

    private final TaskRepository tasks;
    private final String workerId;
    private final EngineMetrics metrics;
    private String cursor;

    public FairClaimer(TaskRepository tasks, String workerId, EngineMetrics metrics) {
        this.tasks = tasks;
        this.workerId = workerId;
        this.metrics = metrics;
    }

    /**
     * Claims up to {@code free} due tasks. A failed fair pass propagates, and nothing was claimed. A failed
     * fill pass is logged and the fair pass's tasks are still returned: they are leased already, and dropping
     * them would leave them idle until their leases expire. The fill pass's slots are tried at the next poll.
     */
    public List<ClaimedTask> claim(int free, Duration lease) {
        FairPass fair = tasks.claimFairShare(workerId, free, lease, cursor);
        metrics.claimPass(ClaimPass.FAIR, fair.tasks().size());
        if (fair.tasks().isEmpty()) {
            return List.of();
        }
        cursor = fair.lastPartition();
        int left = free - fair.tasks().size();
        if (left == 0) {
            return fair.tasks();
        }
        List<ClaimedTask> claimed = new ArrayList<>(fair.tasks());
        try {
            List<ClaimedTask> filled = tasks.claim(workerId, left, lease);
            metrics.claimPass(ClaimPass.FILL, filled.size());
            claimed.addAll(filled);
        } catch (RuntimeException e) {
            log.warn("fill pass failed, keeping the fair pass's tasks: worker=" + workerId
                    + " claimed=" + fair.tasks().size() + " unfilled=" + left, e);
        }
        return claimed;
    }
}
