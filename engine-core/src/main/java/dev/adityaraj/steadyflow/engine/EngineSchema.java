package dev.adityaraj.steadyflow.engine;

/**
 * Where the engine's tables and migrations live. The engine owns the {@code engine} schema
 * and its own Flyway history table in it (ADR 0014).
 */
public final class EngineSchema {

    public static final String NAME = "engine";

    public static final String MIGRATIONS = "classpath:db/migration/engine";

    private EngineSchema() {
    }
}
