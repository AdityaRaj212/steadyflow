package dev.adityaraj.steadyflow.engine.api;

/**
 * What a task asks a worker to do, and so what an attempt was: run the step, or run its compensation (F-15,
 * ADR 0032). Stored as text in {@code task.kind} and {@code step_attempt.kind}.
 */
public enum TaskKind {
    EXECUTE,
    COMPENSATE
}
