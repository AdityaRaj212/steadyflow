package dev.adityaraj.steadyflow.engine.testing;

import java.time.Duration;
import java.util.Random;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import dev.adityaraj.steadyflow.engine.Backoff;
import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.EngineSchema;
import dev.adityaraj.steadyflow.engine.StepProcessor;
import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.internal.StepRepository;
import dev.adityaraj.steadyflow.engine.internal.TaskRepository;
import dev.adityaraj.steadyflow.engine.internal.WorkflowRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A real PostgreSQL 18 with the engine migrations applied, plus the wiring an engine test needs.
 * One container per test class; {@link #reset()} empties the tables between tests.
 */
public final class EngineTestDatabase implements AutoCloseable {

    // Keep in step with deploy/docker-compose.yml.
    public static final String POSTGRES_IMAGE = "postgres:18.7";

    public static final EngineSettings SETTINGS = new EngineSettings(
            Duration.ofSeconds(30),
            new RetryPolicy(Duration.ofMillis(50), Duration.ofSeconds(1), 3),
            Duration.ofSeconds(10),
            Duration.ofSeconds(1));

    private final PostgreSQLContainer container;
    private final HikariDataSource dataSource;
    public final JdbcClient jdbc;
    public final TransactionTemplate transaction;
    public final WorkflowRepository workflows;
    public final StepRepository steps;
    public final TaskRepository tasks;

    public EngineTestDatabase() {
        container = new PostgreSQLContainer(POSTGRES_IMAGE);
        container.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(container.getJdbcUrl());
        config.setUsername(container.getUsername());
        config.setPassword(container.getPassword());
        config.setMaximumPoolSize(16);
        dataSource = new HikariDataSource(config);
        Flyway.configure()
                .dataSource(dataSource)
                .schemas(EngineSchema.NAME)
                .locations(EngineSchema.MIGRATIONS)
                .failOnMissingLocations(true)
                .load()
                .migrate();
        jdbc = JdbcClient.create(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        workflows = new WorkflowRepository(jdbc);
        steps = new StepRepository(jdbc);
        tasks = new TaskRepository(jdbc);
    }

    public WorkflowEngine engine(WorkflowRegistry registry) {
        return new WorkflowEngine(registry, workflows, steps, tasks, transaction);
    }

    public StepProcessor processor(WorkflowRegistry registry, String workerId) {
        return processor(registry, workerId, SETTINGS);
    }

    public StepProcessor processor(WorkflowRegistry registry, String workerId, EngineSettings settings) {
        return processor(registry, workerId, settings, metrics());
    }

    public StepProcessor processor(WorkflowRegistry registry, String workerId, EngineSettings settings,
                                   EngineMetrics metrics) {
        return new StepProcessor(registry, workflows, steps, tasks, transaction, settings, new Backoff(new Random()),
                metrics, workerId);
    }

    /** Meters in a registry of their own, for a test that doesn't look at them. */
    public static EngineMetrics metrics() {
        return new EngineMetrics(new SimpleMeterRegistry());
    }

    /** Live pool statistics, for tests that need to know whether threads waited for a connection. */
    public HikariPoolMXBean pool() {
        return dataSource.getHikariPoolMXBean();
    }

    public void reset() {
        jdbc.sql("TRUNCATE engine.task, engine.step_attempt, engine.step_run, engine.workflow_run").update();
    }

    @Override
    public void close() {
        dataSource.close();
        container.stop();
    }
}
