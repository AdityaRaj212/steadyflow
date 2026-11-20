package dev.adityaraj.steadyflow.engine;

import java.util.concurrent.CompletableFuture;

import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;

/**
 * A worker's live hold on one claimed task, shared by the thread running the step and the threads that
 * heartbeat and shut down (ADR 0004, design.md section 5.3).
 *
 * <p>It carries two things the step's thread can't learn by itself:
 * <ul>
 *   <li>when the lease will expire, by the local monotonic clock, as last extended by a claim or
 *       heartbeat. Recording a result is retried through a database outage only until then;</li>
 *   <li>a stop signal: {@link Stop#LOST} when a heartbeat found that another worker owns the task, and
 *       {@link Stop#RELEASE} when the worker is shutting down and wants the task returned unfinished.
 *       The step's thread reacts only while it waits for the handler, so neither signal interrupts a
 *       database call.</li>
 * </ul>
 */
public final class Lease {

    /** Why the step's thread should stop waiting for its handler. */
    public enum Stop {
        /** Another worker owns the task now. Record nothing. */
        LOST,
        /** The worker is shutting down. Return the task without counting the attempt. */
        RELEASE
    }

    private final ClaimedTask task;
    private final CompletableFuture<Stop> stop = new CompletableFuture<>();
    private volatile long expiresAtNanos;

    /** @param expiresAtNanos a {@link System#nanoTime()} reading: when the claim's lease runs out */
    public Lease(ClaimedTask task, long expiresAtNanos) {
        this.task = task;
        this.expiresAtNanos = expiresAtNanos;
    }

    public ClaimedTask task() {
        return task;
    }

    /** A heartbeat extended the lease. Pass the {@link System#nanoTime()} taken before it was sent. */
    public void extended(long sentAtNanos, long leaseNanos) {
        expiresAtNanos = sentAtNanos + leaseNanos;
    }

    public long expiresAtNanos() {
        return expiresAtNanos;
    }

    public void lost() {
        stop.complete(Stop.LOST);
    }

    public void release() {
        stop.complete(Stop.RELEASE);
    }

    CompletableFuture<Stop> stopSignal() {
        return stop;
    }
}
