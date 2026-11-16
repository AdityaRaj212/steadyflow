package dev.adityaraj.steadyflow.engine.internal;

/** What a task asks a worker to do. COMPENSATE is used by sagas (milestone M8). */
public enum TaskKind {
    EXECUTE,
    COMPENSATE
}
