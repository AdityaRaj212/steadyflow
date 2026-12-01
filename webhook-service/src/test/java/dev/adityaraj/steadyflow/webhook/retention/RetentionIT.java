package dev.adityaraj.steadyflow.webhook.retention;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.engine.EngineMetrics;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.retention.RetentionSettings;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * F-23, ADR 0016 and ADR 0027 with a real worker: a clean-up run starts every second, in batches of 2. Tests make
 * rows old by moving their timestamps back, which is exact where waiting a week is not.
 */
class RetentionIT {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        // HANG holds a request for a minute, so a delivery can be kept in flight for the whole test.
        app = WebhookTestApp.isolated(Duration.ofMinutes(1),
                "--steadyflow.http.request-timeout=50s",
                "--steadyflow.retention.interval=1s",
                "--steadyflow.retention.batch-size=2");
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @Test
    void onlyEventsWhoseDeliveriesAllFinishedLongerAgoThanTheirWindowAreDeleted() {
        String key = app.newTenant("retention");
        String ok = "ok-" + UUID.randomUUID();
        String failing = "fail-" + UUID.randomUUID();
        String hanging = "hang-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, ok, List.of("r.ok"));
        app.newReceiverEndpoint(key, failing, List.of("r.fail"));
        app.newReceiverEndpoint(key, hanging, List.of("r.hang"));
        app.receiver.setMode(failing, TestReceiver.Mode.FAIL);
        app.receiver.setMode(hanging, TestReceiver.Mode.HANG);

        List<String> oldDelivered = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            oldDelivered.add(post(key, "old-" + i, "r.ok"));
        }
        String recentDelivered = post(key, "recent", "r.ok");
        String deadLettered = post(key, "dead", "r.fail");
        List<String> inFlight = List.of(post(key, "in-flight-1", "r.hang"), post(key, "in-flight-2", "r.hang"));
        for (String event : oldDelivered) {
            awaitStatus(key, event, "DELIVERED");
        }
        awaitStatus(key, recentDelivered, "DELIVERED");
        awaitStatus(key, deadLettered, "DEAD_LETTERED");
        WebhookTestApp.await("the hanging deliveries to be in flight", WAIT,
                () -> inFlight.stream().allMatch(event -> attemptCount(event) > 0));
        double deletedBefore = deletedEvents();

        oldDelivered.forEach(event -> age(event, "8 days"));
        age(deadLettered, "8 days");    // inside the 30-day dead-letter window
        inFlight.forEach(event -> age(event, "60 days"));  // old, but not finished

        WebhookTestApp.await("the old delivered events to be deleted", WAIT,
                () -> oldDelivered.stream().noneMatch(RetentionIT::eventExists));
        assertThat(eventExists(recentDelivered)).isTrue();
        assertThat(eventExists(deadLettered)).isTrue();
        assertThat(inFlight).allMatch(RetentionIT::eventExists);
        assertThat(app.jdbc.sql("""
                SELECT count(*) FROM engine.workflow_run w JOIN webhook.delivery d ON d.workflow_id = w.id
                WHERE d.event_id = CAST(:id AS uuid)
                """).param("id", recentDelivered).query(Long.class).single())
                .as("a recent delivery's engine run is kept").isEqualTo(1);
        WebhookTestApp.await("the engine retention to delete the old events' runs", WAIT,
                () -> app.jdbc.sql("""
                        SELECT count(*) FROM engine.workflow_run
                        WHERE workflow_type = 'webhook.delivery' AND updated_at < now() - interval '7 days'
                          AND status = 'COMPLETED'
                        """).query(Long.class).single() == 0);
        assertThat(deletedEvents()).isGreaterThanOrEqualTo(deletedBefore + 5);
        app.receiver.setMode(hanging, TestReceiver.Mode.OK);
    }

    @Test
    void oldUnfinishedEventsDoNotFillEveryBatch() {
        String key = app.newTenant("retention-liveness");
        String ok = "live-ok-" + UUID.randomUUID();
        String hanging = "live-hang-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, ok, List.of("l.ok"));
        app.newReceiverEndpoint(key, hanging, List.of("l.hang"));
        app.receiver.setMode(hanging, TestReceiver.Mode.HANG);
        String delivered = post(key, "live-ok", "l.ok");
        List<String> inFlight = List.of(post(key, "live-hang-1", "l.hang"), post(key, "live-hang-2", "l.hang"));
        awaitStatus(key, delivered, "DELIVERED");
        WebhookTestApp.await("the hanging deliveries to be in flight", WAIT,
                () -> inFlight.stream().allMatch(event -> attemptCount(event) > 0));
        // Old for the 1-minute windows below, young for the app's own clean-up, so nothing else competes here.
        age(delivered, "10 minutes");
        inFlight.forEach(event -> age(event, "10 minutes"));

        // Batches of 2 with two old, unfinished events. If they could be candidates, every batch would be full of
        // events the re-check drops, and the step would defer itself for ever without deleting anything.
        TransactionTemplate transaction = new TransactionTemplate(app.context.getBean(PlatformTransactionManager.class));
        WebhookRetentionRepository history = app.context.getBean(WebhookRetentionRepository.class);
        RetentionSettings settings = new RetentionSettings(Duration.ofMinutes(1), Duration.ofMinutes(1), 2);
        WebhookRetentionRepository.Deleted last = null;
        for (int batch = 0; batch < 20 && (last == null || last.candidates() == settings.batchSize()); batch++) {
            last = transaction.execute(status -> history.deleteFinishedEvents(settings));
        }

        assertThat(last.candidates()).as("a batch came back short, so the step would complete").isLessThan(2);
        assertThat(eventExists(delivered)).isFalse();
        assertThat(inFlight).allMatch(RetentionIT::eventExists);
        app.receiver.setMode(hanging, TestReceiver.Mode.OK);
    }

    @Test
    void aFullBatchDefersToNowByTheDatabaseClockNotTheWorkers() {
        String key = app.newTenant("retention-defer");
        String name = "defer-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("r.defer"));
        String delivered = post(key, "defer-1", "r.defer");
        awaitStatus(key, delivered, "DELIVERED");
        age(delivered, "10 minutes");
        WebhookRetention retention = new WebhookRetention(app.context.getBean(WebhookRetentionRepository.class),
                new TransactionTemplate(app.context.getBean(PlatformTransactionManager.class)),
                new RetentionSettings(Duration.ofMinutes(1), Duration.ofMinutes(1), 1),
                new EngineMetrics(new SimpleMeterRegistry()));

        StepResult result = retention.execute(new StepContext(UUID.randomUUID(), WebhookRetention.WORKFLOW_TYPE, 0, 1,
                "{}", List.of()));

        // A batch of 1 with an old event is full. A time from this JVM's clock would be in the database's future
        // whenever the JVM's clock is ahead, and the next batch would wait that long.
        assertThat(result).isInstanceOfSatisfying(StepResult.Defer.class, d -> assertThat(d.until()).isEmpty());
    }

    @Test
    void anEventIsDeletedTogetherWithItsReplays() {
        String key = app.newTenant("retention-replayed");
        String name = "replayed-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("r.replayed"));
        String event = post(key, "replayed", "r.replayed");
        awaitStatus(key, event, "DELIVERED");
        String replayId = replay(key, deliveryId(key, event));
        awaitDelivery(key, replayId, "DELIVERED");
        age(event, "10 minutes");

        // replay_of points from one delivery to another of the same event; both go in one statement, and PostgreSQL
        // checks the foreign key at the end of it.
        deleteWithOneMinuteWindows();

        assertThat(eventExists(event)).isFalse();
        assertThat(app.jdbc.sql("SELECT count(*) FROM webhook.delivery WHERE id = CAST(:id AS uuid)")
                .param("id", replayId).query(Long.class).single()).isZero();
    }

    @Test
    void anEventWhoseReplayIsStillInFlightIsKept() {
        String key = app.newTenant("retention-replaying");
        String name = "replaying-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("r.replaying"));
        String event = post(key, "replaying", "r.replaying");
        awaitStatus(key, event, "DELIVERED");
        app.receiver.setMode(name, TestReceiver.Mode.HANG);
        replay(key, deliveryId(key, event));
        // Two attempts: the original's, and the replay's, written before its HTTP call. The receiver records a
        // request only once it answers.
        WebhookTestApp.await("the replay to be in flight", WAIT, () -> attemptCount(event) == 2);
        age(event, "10 minutes");

        deleteWithOneMinuteWindows();

        assertThat(eventExists(event)).as("its replay is not finished").isTrue();
        app.receiver.setMode(name, TestReceiver.Mode.OK);
    }

    @Test
    void anIdempotencyKeyCanBeUsedAgainOnceItsEventIsDeleted() {
        String key = app.newTenant("retention-key");
        String name = "key-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("r.key"));
        String first = post(key, "reused-key", "r.key");
        awaitStatus(key, first, "DELIVERED");
        assertThat(post(key, "reused-key", "r.key")).as("still remembered: the same event").isEqualTo(first);

        age(first, "8 days");
        WebhookTestApp.await("the event to be deleted", WAIT, () -> !eventExists(first));

        String second = post(key, "reused-key", "r.key");
        assertThat(second).as("forgotten with its event: a new event").isNotEqualTo(first);
        awaitStatus(key, second, "DELIVERED");
    }

    @Test
    void requeueingADeliveryWhoseEngineRunWasAlreadyRemovedIsAConflict() {
        String key = app.newTenant("retention-requeue");
        String name = "requeue-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("r.requeue"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String event = post(key, "requeue", "r.requeue");
        awaitStatus(key, event, "DEAD_LETTERED");
        String delivery = deliveryId(key, event);
        UUID run = app.jdbc.sql("SELECT workflow_id FROM webhook.delivery WHERE id = CAST(:id AS uuid)")
                .param("id", delivery).query(UUID.class).single();

        // Only the engine's run is old: the moment between the engine's clean-up and the webhook service's.
        app.jdbc.sql("UPDATE engine.workflow_run SET updated_at = now() - interval '31 days' WHERE id = :id")
                .param("id", run).update();
        WebhookTestApp.await("the engine run to be deleted", WAIT, () -> app.jdbc
                .sql("SELECT count(*) FROM engine.workflow_run WHERE id = :id").param("id", run).query(Long.class).single() == 0);

        WebhookTestApp.Reply reply = app.send("POST", "/v1/deliveries/" + delivery + "/requeue", key, Map.of(), null);
        assertThat(reply.status()).as(reply.body()).isEqualTo(409);
        assertThat(app.get("/v1/events/" + event + "/deliveries", key).json().get(0).get("status").asString())
                .as("nothing changed").isEqualTo("DEAD_LETTERED");
    }

    @Test
    void aDeliveryRequeuedWhileRetentionWaitsForItIsKept() throws Exception {
        String key = app.newTenant("retention-race");
        String name = "race-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, name, List.of("r.race"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String event = post(key, "race", "r.race");
        awaitStatus(key, event, "DEAD_LETTERED");
        app.receiver.setMode(name, TestReceiver.Mode.OK);
        // Old for the 1-minute windows used below, still young for the app's own clean-up (7 and 30 days), so only
        // this test's call can delete it. Aged before the lock below, or the update would wait on that lock.
        age(event, "10 minutes");

        // A requeue in progress: its transaction has set the delivery back to PENDING and not yet committed.
        try (Connection requeue = app.context.getBean(DataSource.class).getConnection()) {
            requeue.setAutoCommit(false);
            try (PreparedStatement update = requeue.prepareStatement(
                    "UPDATE webhook.delivery SET status = 'PENDING', updated_at = now() WHERE event_id = CAST(? AS uuid)")) {
                update.setString(1, event);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            // To every other statement, the event still looks old and finished.
            TransactionTemplate transaction = new TransactionTemplate(app.context.getBean(PlatformTransactionManager.class));
            WebhookRetentionRepository history = app.context.getBean(WebhookRetentionRepository.class);
            RetentionSettings settings = new RetentionSettings(Duration.ofMinutes(1), Duration.ofMinutes(1), 100);
            CompletableFuture<WebhookRetentionRepository.Deleted> retention = CompletableFuture.supplyAsync(
                    () -> transaction.execute(status -> history.deleteFinishedEvents(settings)));
            Thread.sleep(500);
            assertThat(retention).as("retention waits for the requeue's lock on the delivery").isNotDone();

            requeue.commit();
            retention.get(10, TimeUnit.SECONDS);
        }

        assertThat(eventExists(event)).as("its delivery is PENDING again, so the event stays").isTrue();
    }

    @Test
    void signingSecretsThatExpiredLongAgoAreDeletedAndTheCurrentOneStays() {
        String key = app.newTenant("retention-secrets");
        UUID endpoint = app.newReceiverEndpoint(key, "secret-" + UUID.randomUUID(), List.of("r.secret"));
        WebhookTestApp.Reply rotated = app.send("POST", "/v1/endpoints/" + endpoint + "/secrets/rotate", key, Map.of(),
                "{\"grace_seconds\":0}");
        assertThat(rotated.status()).as(rotated.body()).isEqualTo(200);
        app.jdbc.sql("""
                UPDATE webhook.endpoint_secret SET expires_at = now() - interval '8 days'
                WHERE endpoint_id = :id AND expires_at IS NOT NULL
                """).param("id", endpoint).update();

        WebhookTestApp.await("the expired secret to be deleted", WAIT, () -> secrets(endpoint) == 1);
        assertThat(app.jdbc.sql("SELECT count(*) FROM webhook.endpoint_secret WHERE endpoint_id = :id AND expires_at IS NULL")
                .param("id", endpoint).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void finishedRangeReplaysAreDeletedAfterTheirRunsWindowAndRunningOnesStay() {
        String key = app.newTenant("retention-range");
        UUID endpoint = app.newReceiverEndpoint(key, "range-" + UUID.randomUUID(), List.of("r.range"));
        // Windows: completed 7d, dead-lettered 30d (the defaults), the same as the range replays' engine runs.
        UUID completedLongAgo = rangeReplay(endpoint, "COMPLETED", "8 days");
        UUID completedRecently = rangeReplay(endpoint, "COMPLETED", "6 days");
        UUID failedWithinItsWindow = rangeReplay(endpoint, "FAILED", "8 days");
        UUID failedLongAgo = rangeReplay(endpoint, "FAILED", "31 days");
        UUID running = rangeReplay(endpoint, "RUNNING", null);
        app.jdbc.sql("UPDATE webhook.range_replay SET created_at = now() - interval '60 days' WHERE id = :id")
                .param("id", running).update();

        WebhookTestApp.await("old finished range replays to be deleted", WAIT,
                () -> !rangeReplayExists(completedLongAgo) && !rangeReplayExists(failedLongAgo));
        assertThat(rangeReplayExists(completedRecently)).isTrue();
        assertThat(rangeReplayExists(failedWithinItsWindow)).isTrue();
        assertThat(rangeReplayExists(running)).as("RUNNING has no finished_at, however old").isTrue();
    }

    /** A range replay row in {@code state}, finished {@code finishedAgo} ago (null: not finished). */
    private static UUID rangeReplay(UUID endpoint, String state, String finishedAgo) {
        UUID id = UUID.randomUUID();
        app.jdbc.sql("""
                INSERT INTO webhook.range_replay (id, tenant_id, endpoint_id, idempotency_key, delivery_status,
                                                  from_time, to_time, state, finished_at)
                SELECT :id, tenant_id, id, :key, 'DEAD_LETTERED', now() - interval '1 day', now(), :state,
                       now() - CAST(:ago AS interval)
                FROM   webhook.endpoint WHERE id = :endpoint
                """)
                .param("id", id).param("key", "k-" + id).param("state", state)
                .param("ago", finishedAgo, java.sql.Types.VARCHAR).param("endpoint", endpoint).update();
        return id;
    }

    private static boolean rangeReplayExists(UUID id) {
        return app.jdbc.sql("SELECT count(*) FROM webhook.range_replay WHERE id = :id").param("id", id)
                .query(Long.class).single() == 1;
    }

    private static String post(String key, String idempotencyKey, String type) {
        WebhookTestApp.Reply reply = app.postEvent(key, idempotencyKey, type, "{}");
        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        return reply.json().get("event_id").asString();
    }

    /** Moves the event, its deliveries and their engine runs back by {@code age}, as if they finished that long ago. */
    private static void age(String eventId, String age) {
        app.jdbc.sql("UPDATE webhook.event SET created_at = created_at - CAST(:age AS interval) WHERE id = CAST(:id AS uuid)")
                .param("age", age).param("id", eventId).update();
        app.jdbc.sql("""
                UPDATE webhook.delivery SET created_at = created_at - CAST(:age AS interval),
                                            updated_at = updated_at - CAST(:age AS interval)
                WHERE event_id = CAST(:id AS uuid)
                """).param("age", age).param("id", eventId).update();
        app.jdbc.sql("""
                UPDATE engine.workflow_run SET updated_at = updated_at - CAST(:age AS interval)
                WHERE id IN (SELECT workflow_id FROM webhook.delivery WHERE event_id = CAST(:id AS uuid))
                """).param("age", age).param("id", eventId).update();
    }

    private static String replay(String key, String deliveryId) {
        WebhookTestApp.Reply reply = app.send("POST", "/v1/deliveries/" + deliveryId + "/replay", key,
                Map.of("Idempotency-Key", "replay-" + deliveryId), null);
        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        return reply.json().get("id").asString();
    }

    private static void awaitDelivery(String key, String deliveryId, String status) {
        WebhookTestApp.await("delivery " + deliveryId + " to be " + status, WAIT, () -> status.equals(
                app.get("/v1/deliveries/" + deliveryId, key).json().get("status").asString()));
    }

    /** Batches with 1-minute windows until one comes back short, as the clean-up step would. */
    private static void deleteWithOneMinuteWindows() {
        TransactionTemplate transaction = new TransactionTemplate(app.context.getBean(PlatformTransactionManager.class));
        WebhookRetentionRepository history = app.context.getBean(WebhookRetentionRepository.class);
        RetentionSettings settings = new RetentionSettings(Duration.ofMinutes(1), Duration.ofMinutes(1), 100);
        WebhookRetentionRepository.Deleted last;
        do {
            last = transaction.execute(status -> history.deleteFinishedEvents(settings));
        } while (last.candidates() == settings.batchSize());
    }

    private static boolean eventExists(String eventId) {
        return app.jdbc.sql("SELECT count(*) FROM webhook.event WHERE id = CAST(:id AS uuid)")
                .param("id", eventId).query(Long.class).single() == 1;
    }

    private static long attemptCount(String eventId) {
        return app.jdbc.sql("""
                SELECT count(*) FROM webhook.delivery_attempt a JOIN webhook.delivery d ON d.id = a.delivery_id
                WHERE d.event_id = CAST(:id AS uuid)
                """).param("id", eventId).query(Long.class).single();
    }

    private static long secrets(UUID endpoint) {
        return app.jdbc.sql("SELECT count(*) FROM webhook.endpoint_secret WHERE endpoint_id = :id")
                .param("id", endpoint).query(Long.class).single();
    }

    private static String deliveryId(String key, String eventId) {
        return app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0).get("id").asString();
    }

    private static void awaitStatus(String key, String eventId, String status) {
        WebhookTestApp.await("event " + eventId + " to be " + status, WAIT, () -> status.equals(
                app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0).get("status").asString()));
    }

    private static double deletedEvents() {
        return app.metric(EngineMetrics.RETENTION_DELETED, "COUNT", "table:webhook.event");
    }
}
