package dev.adityaraj.steadyflow.webhook.config;

/** What a process runs. One image serves every role (ADR 0003). */
public enum Role {
    /** Serves the REST API. */
    API,
    /** Claims and executes engine tasks. */
    WORKER
}
