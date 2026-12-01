package dev.adityaraj.steadyflow.webhook.retention;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.retention.RetentionSettings;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for deleting finished webhook history (F-23). The unit is an event: it goes, with its deliveries and their
 * attempts, once every delivery is terminal and older than its window. Runs inside one short transaction per
 * batch, which the caller opens.
 */
@Repository
public class WebhookRetentionRepository {

    /**
     * Rows one batch deleted, per table. {@code candidates}: events picked before the re-check; a full batch of
     * candidates means more may be left.
     */
    public record Deleted(int candidates, long events, long deliveries, long attempts) {
    }

    /** A delivery that is terminal and older than its window, as SQL over the alias {@code d}. */
    private static final String FINISHED_LONG_AGO = """
            ((d.status = 'DELIVERED'     AND d.updated_at < now() - make_interval(secs => :completed))
          OR (d.status = 'DEAD_LETTERED' AND d.updated_at < now() - make_interval(secs => :deadLettered)))""";

    private final JdbcClient jdbc;

    public WebhookRetentionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Deletes up to {@code batchSize} finished events. Requeue can move a delivery from DEAD_LETTERED back to
     * PENDING at any moment, so the candidates' deliveries are locked and checked again before anything is
     * deleted:
     * <ol>
     *   <li>pick candidate events and lock them, skipping any another clean-up holds;</li>
     *   <li>lock their deliveries, waiting for a requeue in progress to commit or roll back;</li>
     *   <li>drop every candidate with a delivery that, now, is not terminal and old;</li>
     *   <li>delete the rest's attempts, deliveries and events.</li>
     * </ol>
     * Under READ COMMITTED each statement sees what committed before it began, so step 3 sees a requeue that
     * committed during step 2. A requeue arriving later waits on step 2's locks and then finds its delivery
     * gone, which RequeueService turns into a 409 and a rollback.
     */
    public Deleted deleteFinishedEvents(RetentionSettings settings) {
        List<UUID> candidates = jdbc.sql("""
                SELECT e.id FROM webhook.event e
                WHERE  e.created_at < now() - make_interval(secs => :shortest)
                AND    NOT EXISTS (SELECT 1 FROM webhook.delivery d WHERE d.event_id = e.id AND NOT %s)
                -- An event that matched no endpoint has no deliveries; it is kept for the completed window.
                AND   (EXISTS (SELECT 1 FROM webhook.delivery d WHERE d.event_id = e.id)
                       OR e.created_at < now() - make_interval(secs => :completed))
                LIMIT  :limit
                FOR UPDATE OF e SKIP LOCKED
                """.formatted(FINISHED_LONG_AGO))
                .param("shortest", seconds(settings.shortest()))
                .param("completed", seconds(settings.completed()))
                .param("deadLettered", seconds(settings.deadLettered()))
                .param("limit", settings.batchSize())
                .query(UUID.class)
                .list();
        if (candidates.isEmpty()) {
            return new Deleted(0, 0, 0, 0);
        }
        jdbc.sql("SELECT id FROM webhook.delivery WHERE event_id IN (:events) FOR UPDATE")
                .param("events", candidates)
                .query(UUID.class)
                .list();
        Set<UUID> keep = new HashSet<>(candidates);
        keep.removeAll(jdbc.sql("SELECT DISTINCT d.event_id FROM webhook.delivery d WHERE d.event_id IN (:events) AND NOT "
                        + FINISHED_LONG_AGO)
                .param("events", candidates)
                .param("completed", seconds(settings.completed()))
                .param("deadLettered", seconds(settings.deadLettered()))
                .query(UUID.class)
                .list());
        if (keep.isEmpty()) {
            return new Deleted(candidates.size(), 0, 0, 0);
        }
        long attempts = jdbc.sql("""
                DELETE FROM webhook.delivery_attempt
                WHERE delivery_id IN (SELECT id FROM webhook.delivery WHERE event_id IN (:events))
                """).param("events", keep).update();
        long deliveries = jdbc.sql("DELETE FROM webhook.delivery WHERE event_id IN (:events)").param("events", keep).update();
        long events = jdbc.sql("DELETE FROM webhook.event WHERE id IN (:events)").param("events", keep).update();
        return new Deleted(candidates.size(), events, deliveries, attempts);
    }

    /**
     * Deletes up to {@code limit} signing secrets that expired longer ago than {@code completed} (ADR 0025). An
     * expired secret signs nothing, and an endpoint's current secret has no expiry, so none still in use goes.
     */
    public long deleteExpiredSecrets(Duration completed, int limit) {
        return jdbc.sql("""
                DELETE FROM webhook.endpoint_secret
                WHERE id IN (SELECT id FROM webhook.endpoint_secret
                             WHERE expires_at < now() - make_interval(secs => :completed) LIMIT :limit)
                """)
                .param("completed", seconds(completed))
                .param("limit", limit)
                .update();
    }

    /**
     * Deletes up to {@code settings.batchSize()} finished range replays (ADR 0029): COMPLETED ones after the
     * completed window, FAILED ones after the dead-lettered window, the windows their engine runs are kept for.
     * Nothing references a range replay, so it goes on its own. A RUNNING one has no {@code finished_at}.
     */
    public long deleteFinishedRangeReplays(RetentionSettings settings) {
        return jdbc.sql("""
                DELETE FROM webhook.range_replay
                WHERE id IN (SELECT id FROM webhook.range_replay
                             WHERE (state = 'COMPLETED' AND finished_at < now() - make_interval(secs => :completed))
                             OR    (state = 'FAILED'    AND finished_at < now() - make_interval(secs => :deadLettered))
                             LIMIT :limit)
                """)
                .param("completed", seconds(settings.completed()))
                .param("deadLettered", seconds(settings.deadLettered()))
                .param("limit", settings.batchSize())
                .update();
    }

    private static double seconds(Duration duration) {
        return duration.toNanos() / 1_000_000_000.0;
    }
}
