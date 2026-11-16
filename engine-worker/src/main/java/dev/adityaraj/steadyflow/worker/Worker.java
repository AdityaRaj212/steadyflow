package dev.adityaraj.steadyflow.worker;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.adityaraj.steadyflow.engine.StepProcessor;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * Polls for due tasks and runs each on its own virtual thread, bounded by {@code maxInFlight} permits
 * (ADR 0015). The claim asks only for as many tasks as there are free permits, so a worker never
 * leases work it cannot start.
 *
 * <p>Idle back-off: after an empty claim the pause doubles from {@code pollIntervalMin} up to
 * {@code pollIntervalMax}, and resets as soon as a claim returns work. Database errors are logged and
 * treated like an empty claim, so an outage makes the worker back off rather than crash (S-7).
 *
 * <p>Milestone M1. Heartbeats, execution timeouts and returning in-flight tasks on shutdown arrive in M3.
 */
public class Worker {

    private static final Log log = LogFactory.getLog(Worker.class);

    private final String workerId;
    private final TaskRepository tasks;
    private final StepProcessor processor;
    private final EngineSettings engineSettings;
    private final WorkerSettings settings;

    private final Semaphore permits;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Thread pollThread;
    private volatile ExecutorService executor;

    public Worker(String workerId, TaskRepository tasks, StepProcessor processor, EngineSettings engineSettings,
                  WorkerSettings settings) {
        this.workerId = workerId;
        this.tasks = tasks;
        this.processor = processor;
        this.engineSettings = engineSettings;
        this.settings = settings;
        this.permits = new Semaphore(settings.maxInFlight());
    }

    public String id() {
        return workerId;
    }

    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("steadyflow-step-", 0).factory());
        pollThread = new Thread(this::pollLoop, "steadyflow-poll-" + workerId);
        pollThread.start();
        log.info("worker started: worker=" + workerId + " maxInFlight=" + settings.maxInFlight());
    }

    /** Stops claiming, then waits up to {@code shutdownGrace} for in-flight steps. */
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        pollThread.interrupt();
        try {
            pollThread.join(settings.shutdownGrace().toMillis());
            executor.shutdown();
            if (!executor.awaitTermination(settings.shutdownGrace().toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("worker stopped with steps still in flight: worker=" + workerId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.info("worker stopped: worker=" + workerId);
    }

    public boolean isRunning() {
        return running.get();
    }

    private void pollLoop() {
        Duration pause = settings.pollIntervalMin();
        while (running.get()) {
            int claimed = pollOnce();
            if (claimed > 0) {
                pause = settings.pollIntervalMin();
                continue;
            }
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                return;
            }
            pause = min(pause.multipliedBy(2), settings.pollIntervalMax());
        }
    }

    /** One claim of up to the free permits. Returns how many tasks were claimed. */
    int pollOnce() {
        int free = permits.availablePermits();
        if (free == 0) {
            return 0;
        }
        List<ClaimedTask> claimed;
        try {
            claimed = tasks.claim(workerId, free, engineSettings.leaseDuration());
        } catch (RuntimeException e) {
            log.warn("claim failed, backing off: worker=" + workerId, e);
            return 0;
        }
        for (ClaimedTask task : claimed) {
            // Permits are released by the step itself, so acquire cannot block here for long:
            // we only ever claim as many as were free a moment ago.
            permits.acquireUninterruptibly();
            executor.execute(() -> {
                try {
                    processor.process(task);
                } catch (RuntimeException e) {
                    // The task stays leased and returns when the lease expires; the next claim counts as an attempt.
                    log.error("step processing failed: worker=" + workerId + " workflow=" + task.workflowId()
                            + " step=" + task.stepIndex() + " task=" + task.id(), e);
                } finally {
                    permits.release();
                }
            });
        }
        return claimed.size();
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
