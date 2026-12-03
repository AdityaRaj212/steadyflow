package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import com.zaxxer.hikari.HikariDataSource;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** ADR 0032: V5 gives every existing attempt the kind EXECUTE, and makes the kind part of the attempt's key. */
class StepAttemptKindMigrationIT {

    @Test
    void attemptsRecordedBeforeV5BecomeExecuteAttemptsAndACompensationCanReuseTheirNumbers() {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer(EngineTestDatabase.POSTGRES_IMAGE)) {
            postgres.start();
            try (HikariDataSource dataSource = new HikariDataSource()) {
                dataSource.setJdbcUrl(postgres.getJdbcUrl());
                dataSource.setUsername(postgres.getUsername());
                dataSource.setPassword(postgres.getPassword());
                JdbcClient jdbc = JdbcClient.create(dataSource);
                UUID run = UUID.randomUUID();

                migrate(dataSource, "4");
                jdbc.sql("""
                        INSERT INTO engine.workflow_run (id, workflow_type, idempotency_key, partition_key, input, status)
                        VALUES (:id, 't', 'k', 'p', '{}', 'COMPLETED')
                        """).param("id", run).update();
                jdbc.sql("INSERT INTO engine.step_run (workflow_id, step_index, status) VALUES (:id, 0, 'COMPLETED')")
                        .param("id", run).update();
                jdbc.sql("""
                        INSERT INTO engine.step_attempt (workflow_id, step_index, attempt, worker_id, outcome)
                        VALUES (:id, 0, 1, 'w1', 'COMPLETED')
                        """).param("id", run).update();

                migrate(dataSource, "5");

                assertThat(jdbc.sql("SELECT kind FROM engine.step_attempt").query(String.class).single())
                        .isEqualTo("EXECUTE");
                jdbc.sql("""
                        INSERT INTO engine.step_attempt (workflow_id, step_index, kind, attempt, worker_id)
                        VALUES (:id, 0, 'COMPENSATE', 1, 'w1')
                        """).param("id", run).update();
                assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO engine.step_attempt (workflow_id, step_index, kind, attempt, worker_id)
                        VALUES (:id, 0, 'EXECUTE', 1, 'w2')
                        """).param("id", run).update())
                        .as("still one row per claim of each kind").isInstanceOf(DuplicateKeyException.class);
            }
        }
    }

    private static void migrate(HikariDataSource dataSource, String target) {
        Flyway.configure()
                .dataSource(dataSource)
                .schemas(EngineSchema.NAME)
                .locations(EngineSchema.MIGRATIONS)
                .target(MigrationVersion.fromVersion(target))
                .load()
                .migrate();
    }
}
