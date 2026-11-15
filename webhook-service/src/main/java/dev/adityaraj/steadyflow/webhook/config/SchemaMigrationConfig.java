package dev.adityaraj.steadyflow.webhook.config;

import javax.sql.DataSource;

import dev.adityaraj.steadyflow.engine.EngineSchema;
import org.flywaydb.core.Flyway;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

/**
 * Runs each module's migrations with its own Flyway instance and history table, engine first
 * (ADR 0014, wiring in ADR 0020).
 *
 * <p>Defining any {@link Flyway} bean switches off Spring Boot's Flyway auto-configuration, so both
 * instances are defined here and {@code spring.flyway.*} properties have no effect.
 * Boot still treats every {@link FlywayMigrationInitializer} bean as a database initializer, so beans
 * that use the database (such as {@code JdbcClient}) are created only after both have run.
 */
@Configuration(proxyBeanMethods = false)
class SchemaMigrationConfig {

    static final String WEBHOOK_SCHEMA = "webhook";
    static final String WEBHOOK_MIGRATIONS = "classpath:db/migration/webhook";

    @Bean
    Flyway engineFlyway(DataSource dataSource) {
        return flyway(dataSource, EngineSchema.NAME, EngineSchema.MIGRATIONS);
    }

    @Bean
    Flyway webhookFlyway(DataSource dataSource) {
        return flyway(dataSource, WEBHOOK_SCHEMA, WEBHOOK_MIGRATIONS);
    }

    @Bean
    FlywayMigrationInitializer engineFlywayInitializer(Flyway engineFlyway) {
        return new FlywayMigrationInitializer(engineFlyway);
    }

    @Bean
    @DependsOn("engineFlywayInitializer")
    FlywayMigrationInitializer webhookFlywayInitializer(Flyway webhookFlyway) {
        return new FlywayMigrationInitializer(webhookFlyway);
    }

    private static Flyway flyway(DataSource dataSource, String schema, String location) {
        return Flyway.configure()
                .dataSource(dataSource)
                // The first schema holds this module's flyway_schema_history table. Flyway creates it if missing.
                .schemas(schema)
                .locations(location)
                // A typo in the location must fail startup, not silently skip every migration.
                .failOnMissingLocations(true)
                .load();
    }
}
