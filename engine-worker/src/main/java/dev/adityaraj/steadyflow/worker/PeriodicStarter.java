package dev.adityaraj.steadyflow.worker;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * Starts each of {@code workflowTypes} once per {@code period} (ADR 0016). Every worker runs one of these; the
 * engine's idempotency key on the period makes all but the first start of a period a no-op, so the work runs
 * once per period however many workers tick, and still runs if some of them are down.
 *
 * <p>It ticks every {@code min(period, 1 minute)}, so a period is started within about a minute of its beginning
 * while any worker is up. A tick that finds the run already started costs one conflicting insert. If every
 * worker is down for a whole period, that period is skipped: the next period's run covers it, because a run
 * deletes everything past its window, not only what became old during its own period.
 */
public class PeriodicStarter {

    private static final Log log = LogFactory.getLog(PeriodicStarter.class);
    private static final Duration MAX_TICK = Duration.ofMinutes(1);
    /** Engine work that belongs to no tenant. */
    public static final String PARTITION = "system";

    private final WorkflowEngine engine;
    private final List<String> workflowTypes;
    private final Duration period;
    private ScheduledExecutorService scheduler;

    public PeriodicStarter(WorkflowEngine engine, List<String> workflowTypes, Duration period) {
        this.engine = engine;
        this.workflowTypes = List.copyOf(workflowTypes);
        this.period = period;
    }

    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        Duration tick = period.compareTo(MAX_TICK) < 0 ? period : MAX_TICK;
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("steadyflow-periodic-starter").daemon().factory());
        scheduler.scheduleWithFixedDelay(this::tick, 0, tick.toNanos(), TimeUnit.NANOSECONDS);
        log.info("periodic starter started: types=" + workflowTypes + " period=" + period + " tick=" + tick);
    }

    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /** Starts this period's run of each type, if no process has yet. Never throws: a throwing task is never rescheduled. */
    void tick() {
        for (String type : workflowTypes) {
            try {
                WorkflowEngine.StartResult result = engine.startOncePerPeriod(type, period, PARTITION);
                if (result.created()) {
                    log.info("periodic workflow started: type=" + type + " workflow=" + result.workflowId());
                }
            } catch (RuntimeException e) {
                // The database may be down (S-7); the next tick tries again.
                log.warn("periodic workflow not started, retrying next tick: type=" + type, e);
            }
        }
    }
}
