package dev.adityaraj.steadyflow.worker;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.WorkflowRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * Refreshes the gauges that need a query, {@code steadyflow.queue.oldest_due_age} and {@code steadyflow.dlq.size},
 * on a fixed interval rather than on each scrape (design.md section 9). So a scrape never waits on the database,
 * and many scrapes never become many queries. Each query is one short statement with no transaction around it.
 *
 * <p>Both are facts about the whole system, so every worker reports the same value: take the max across
 * workers, never the sum. If a refresh fails, the gauges show NaN until the next one succeeds.
 */
public class QueueGauges {

    private static final Log log = LogFactory.getLog(QueueGauges.class);

    private final TaskRepository tasks;
    private final WorkflowRepository workflows;
    private final EngineMetrics metrics;
    private final Duration interval;
    private ScheduledExecutorService scheduler;

    public QueueGauges(TaskRepository tasks, WorkflowRepository workflows, EngineMetrics metrics, Duration interval) {
        this.tasks = tasks;
        this.workflows = workflows;
        this.metrics = metrics;
        this.interval = interval;
    }

    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("steadyflow-queue-gauges").daemon().factory());
        scheduler.scheduleWithFixedDelay(this::refresh, 0, interval.toNanos(), TimeUnit.NANOSECONDS);
    }

    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /** One refresh. Never throws: a scheduled task that throws is never run again. */
    void refresh() {
        try {
            metrics.queue(tasks.oldestDueAge(), workflows.countByStatus(WorkflowStatus.DEAD_LETTERED));
        } catch (RuntimeException e) {
            metrics.queueUnknown();
            log.warn("queue gauges not refreshed, showing NaN until a refresh succeeds", e);
        }
    }
}
