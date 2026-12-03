package dev.adityaraj.steadyflow.worker;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.FairClaimer;
import dev.adityaraj.steadyflow.engine.Lease;
import dev.adityaraj.steadyflow.engine.StepProcessor;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * Polls for due tasks and runs each on its own virtual thread, bounded by {@code maxInFlight} permits
 * (ADR 0015). The claim asks only for as many tasks as there are free permits, so a worker never
 * leases work it cannot start. The claim is fair across partitions (ADR 0031): the free slots split evenly between
 * the partitions with due work, in rotation, then the slots left oldest first.
 *
 * <p>Idle back-off: after an empty claim the pause doubles from {@code pollIntervalMin} up to
 * {@code pollIntervalMax}, and resets as soon as a claim returns work. A full worker doesn't back off: it
 * waits for a permit and claims as soon as one is free. Database errors are logged and
 * treated like an empty claim, so an outage makes the worker back off rather than crash (S-7).
 *
 * <p>Heartbeats (ADR 0004): every lease/3, one statement extends the lease of every task in flight. A
 * task whose token no longer matches has been taken by another worker: its {@link Lease} is marked lost,
 * which interrupts the step early instead of letting it finish work that will be rejected. Lease/3
 * tolerates two missed heartbeats before a lease expires.
 *
 * <p>Shutdown (S-6): stop claiming, let in-flight steps finish for {@code shutdownGrace}, then return the
 * rest to the queue at once without counting their attempts.
 */
public class Worker {

    private static final Log log = LogFactory.getLog(Worker.class);

    private final String workerId;
    private final TaskRepository tasks;
    private final FairClaimer claimer;
    private final StepProcessor processor;
    private final EngineSettings engineSettings;
    private final WorkerSettings settings;
    private final EngineMetrics metrics;

    private final Semaphore permits;
    private final Map<Long, Lease> inFlight = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Thread pollThread;
    private volatile ExecutorService executor;
    private volatile ScheduledExecutorService heartbeats;

    public Worker(String workerId, TaskRepository tasks, StepProcessor processor, EngineSettings engineSettings,
                  WorkerSettings settings, EngineMetrics metrics) {
        this.workerId = workerId;
        this.tasks = tasks;
        this.claimer = new FairClaimer(tasks, workerId, metrics);
        this.processor = processor;
        this.engineSettings = engineSettings;
        this.settings = settings;
        this.metrics = metrics;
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
        heartbeats = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("steadyflow-heartbeat-" + workerId).daemon().factory());
        long interval = heartbeatInterval().toNanos();
        heartbeats.scheduleWithFixedDelay(() -> {
            try {
                heartbeat();
            } catch (RuntimeException e) {
                // A scheduled task that throws is never run again, so nothing may escape.
                log.error("heartbeat crashed: worker=" + workerId, e);
            }
        }, interval, interval, TimeUnit.NANOSECONDS);
        pollThread = new Thread(this::pollLoop, "steadyflow-poll-" + workerId);
        pollThread.start();
        log.info("worker started: worker=" + workerId + " maxInFlight=" + settings.maxInFlight()
                + " lease=" + engineSettings.leaseDuration() + " heartbeat=" + heartbeatInterval());
    }

    /**
     * Stops claiming, lets in-flight steps finish for up to {@code shutdownGrace}, then returns the
     * unfinished ones to the queue uncounted and waits up to {@code releaseTimeout} for that. Heartbeats
     * continue until the end, so a step still finishing doesn't lose its lease meanwhile.
     */
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        pollThread.interrupt();
        try {
            pollThread.join(settings.shutdownGrace().toMillis());
            executor.shutdown();
            if (!executor.awaitTermination(settings.shutdownGrace().toMillis(), TimeUnit.MILLISECONDS)) {
                log.info("returning unfinished tasks: worker=" + workerId + " count=" + inFlight.size());
                inFlight.values().forEach(Lease::release);
                if (!executor.awaitTermination(settings.releaseTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                    log.warn("worker stopped before every task was returned; the rest come back when their leases expire: worker="
                            + workerId + " count=" + inFlight.size());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            heartbeats.shutdownNow();
        }
        log.info("worker stopped: worker=" + workerId);
    }

    public boolean isRunning() {
        return running.get();
    }

    private Duration heartbeatInterval() {
        return engineSettings.leaseDuration().dividedBy(3);
    }

    private void pollLoop() {
        Duration pause = settings.pollIntervalMin();
        while (running.get()) {
            try {
                awaitFreePermit();
            } catch (InterruptedException e) {
                return;
            }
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

    /**
     * Blocks until at least one permit is free, without taking it. A full worker is busy, not idle: if it
     * slept and doubled its pause like after an empty claim, it would leave slots unused for up to
     * {@code pollIntervalMax} after its steps finished (ADR 0031). Interrupted by {@link #stop()}.
     */
    private void awaitFreePermit() throws InterruptedException {
        permits.acquire();
        permits.release();
    }

    /** One claim of up to the free permits. Returns how many tasks were claimed. */
    int pollOnce() {
        int free = permits.availablePermits();
        if (free == 0) {
            return 0;
        }
        List<ClaimedTask> claimed;
        // Taken before the claim is sent, so the local expiry estimate is never later than the database's.
        long sentAt = System.nanoTime();
        try {
            claimed = claimer.claim(free, engineSettings.leaseDuration());
        } catch (RuntimeException e) {
            log.warn("claim failed, backing off: worker=" + workerId, e);
            return 0;
        }
        for (ClaimedTask task : claimed) {
            metrics.claimed(task);
            // Permits are released by the step itself, so acquire cannot block here for long:
            // we only ever claim as many as were free a moment ago.
            permits.acquireUninterruptibly();
            Lease lease = new Lease(task, sentAt + engineSettings.leaseDuration().toNanos());
            inFlight.put(task.id(), lease);
            executor.execute(() -> {
                try {
                    processor.process(lease);
                } catch (RuntimeException e) {
                    // The task stays leased and returns when the lease expires; the next claim counts as an attempt.
                    log.error("step processing failed: worker=" + workerId + " workflow=" + task.workflowId()
                            + " step=" + task.stepIndex() + " task=" + task.id(), e);
                } finally {
                    inFlight.remove(task.id());
                    permits.release();
                }
            });
        }
        return claimed.size();
    }

    /** One batched heartbeat for every task in flight. Package-private so tests can trigger one. */
    void heartbeat() {
        Map<Long, Lease> snapshot = new HashMap<>(inFlight);
        if (snapshot.isEmpty()) {
            return;
        }
        Map<Long, Long> tokens = new HashMap<>();
        snapshot.forEach((id, lease) -> tokens.put(id, lease.task().leaseToken()));
        long sentAt = System.nanoTime();
        Set<Long> extended;
        try {
            extended = tasks.extendLeases(tokens, engineSettings.leaseDuration());
        } catch (RuntimeException e) {
            // Leases are not marked lost on a failed heartbeat: the database may simply be unreachable.
            // If they do expire meanwhile, the fence rejects this worker's results.
            log.warn("heartbeat failed: worker=" + workerId + " tasks=" + snapshot.size(), e);
            return;
        }
        long leaseNanos = engineSettings.leaseDuration().toNanos();
        snapshot.forEach((id, lease) -> {
            if (extended.contains(id)) {
                lease.extended(sentAt, leaseNanos);
            } else if (inFlight.containsKey(id)) {
                // Either another worker owns it now, or this worker recorded its result a moment ago and the
                // token moved. In the second case the step is no longer waiting and the signal is ignored.
                lease.lost();
            }
        });
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
