package dev.adityaraj.steadyflow.webhook.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

import dev.adityaraj.steadyflow.chaos.receiver.TestReceiver;
import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.webhook.testing.WebhookTestApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * {@code POST /v1/endpoints/{id}/replay} (F-12, ADR 0029): an endpoint's deliveries in a window are replayed in
 * the background, in batches. Test apps use batches of 2.
 *
 * <p>Some tests drive the batch step by hand, on a range replay inserted without an engine run, so no worker
 * picks it up and a batch can be run twice on purpose.
 */
class RangeReplayIT {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static WebhookTestApp app;

    @BeforeAll
    static void start() {
        // Several deliveries fail on purpose to be dead-lettered, which would open the circuit at the default
        // threshold and hold them back instead.
        app = WebhookTestApp.isolated(Duration.ofSeconds(30), "--steadyflow.circuit.failure-threshold=1000");
    }

    @AfterAll
    static void stop() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void deadLetteredDeliveriesInTheWindowAreReplayedInBatches() {
        String key = app.newTenant("range-ok");
        String name = "range-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("a.b"));
        String otherName = "range-other-" + UUID.randomUUID();
        app.newReceiverEndpoint(key, otherName, List.of("c.d"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        app.receiver.setMode(otherName, TestReceiver.Mode.FAIL);
        List<String> events = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            events.add(event(key, "ok-" + i, "a.b"));
        }
        String otherEndpointsEvent = event(key, "ok-other", "c.d");
        List<String> originals = new ArrayList<>();
        for (String eventId : events) {
            originals.add(awaitOnlyDelivery(key, eventId, "DEAD_LETTERED"));
        }
        String otherEndpoints = awaitOnlyDelivery(key, otherEndpointsEvent, "DEAD_LETTERED");
        // Before the window.
        String tooOld = originals.removeLast();
        app.jdbc.sql("UPDATE webhook.delivery SET created_at = created_at - interval '2 hours' WHERE id = CAST(:id AS uuid)")
                .param("id", tooOld).update();
        app.receiver.setMode(name, TestReceiver.Mode.OK);
        String delivered = awaitOnlyDelivery(key, event(key, "ok-delivered", "a.b"), "DELIVERED");

        WebhookTestApp.Reply reply = rangeReplay(key, endpoint, "range-1", window("DEAD_LETTERED"));

        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        assertThat(reply.json().get("state").asString()).isEqualTo("RUNNING");
        assertThat(reply.json().get("status").asString()).isEqualTo("DEAD_LETTERED");
        JsonNode done = awaitJob(key, endpoint, reply.json().get("id").asString(), "COMPLETED");
        assertThat(done.get("replayed").asInt()).as("five deliveries, in batches of two").isEqualTo(5);
        assertThat(done.get("skipped").asInt()).isZero();
        assertThat(done.get("finished_at").isNull()).isFalse();
        for (String original : originals) {
            assertThat(replaysOf(original)).as("replayed once: " + original).isEqualTo(1);
            awaitStatus(key, onlyReplayOf(original), "DELIVERED");
        }
        assertThat(replaysOf(tooOld)).isZero();
        assertThat(replaysOf(delivered)).as("status filter").isZero();
        assertThat(replaysOf(otherEndpoints)).as("another endpoint").isZero();
        List<String> expected = new ArrayList<>(events.subList(0, 5));
        expected.add(deliveryEvent(delivered));
        assertThat(app.receiver.applied(name)).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void theLatestDeliveryOfEachEventIsWhatMatchesSoTheSameWindowIsNeverSentTwice() {
        String key = app.newTenant("range-latest");
        String name = "range-latest-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("a.b"));
        // An event whose original was delivered, but whose single replay was dead-lettered: its latest delivery failed.
        String deliveredOriginal = awaitOnlyDelivery(key, event(key, "latest-0", "a.b"), "DELIVERED");
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        WebhookTestApp.Reply single = app.send("POST", "/v1/deliveries/" + deliveredOriginal + "/replay", key,
                Map.of("Idempotency-Key", "single"), null);
        String failedSingleReplay = single.json().get("id").asString();
        awaitStatus(key, failedSingleReplay, "DEAD_LETTERED");
        List<String> originals = List.of(
                awaitOnlyDelivery(key, event(key, "latest-1", "a.b"), "DEAD_LETTERED"),
                awaitOnlyDelivery(key, event(key, "latest-2", "a.b"), "DEAD_LETTERED"),
                failedSingleReplay);

        // The endpoint is still failing, so the first replays are dead-lettered too.
        JsonNode first = awaitJob(key, endpoint, startedJob(key, endpoint, "first"), "COMPLETED");
        assertThat(first.get("replayed").asInt()).as("the delivered event's failed replay counts").isEqualTo(3);
        assertThat(replaysOf(deliveredOriginal)).as("only its single replay").isEqualTo(1);
        List<String> firstReplays = originals.stream().map(RangeReplayIT::onlyReplayOf).toList();
        firstReplays.forEach(r -> awaitStatus(key, r, "DEAD_LETTERED"));

        app.receiver.setMode(name, TestReceiver.Mode.OK);
        assertThat(awaitJob(key, endpoint, startedJob(key, endpoint, "second"), "COMPLETED").get("replayed").asInt()).isEqualTo(3);
        for (int i = 0; i < 3; i++) {
            assertThat(replaysOf(originals.get(i))).as("an earlier delivery isn't replayed again").isEqualTo(1);
            String secondReplay = onlyReplayOf(firstReplays.get(i));
            awaitStatus(key, secondReplay, "DELIVERED");
        }

        JsonNode third = awaitJob(key, endpoint, startedJob(key, endpoint, "third"), "COMPLETED");
        assertThat(third.get("replayed").asInt()).as("every event's latest delivery is DELIVERED now").isZero();
        assertThat(third.get("skipped").asInt()).as("so none is even picked").isZero();
        assertThat(app.receiver.applied(name)).hasSize(3);
    }

    @Test
    void aRepeatReturnsTheSameJobAndTheRequestIsChecked() {
        String key = app.newTenant("range-checks");
        UUID endpoint = app.newReceiverEndpoint(key, "range-checks-" + UUID.randomUUID(), List.of("a.b"));
        String body = window("DEAD_LETTERED");

        WebhookTestApp.Reply first = rangeReplay(key, endpoint, "same", body);
        WebhookTestApp.Reply again = rangeReplay(key, endpoint, "same", body);
        assertThat(again.status()).as(again.body()).isEqualTo(202);
        assertThat(again.json().get("id").asString()).isEqualTo(first.json().get("id").asString());
        assertThat(rangeReplay(key, endpoint, "same", window("DELIVERED")).status())
                .as("same key, different request").isEqualTo(409);
        assertThat(rangeReplay(key, endpoint, null, body).status()).as("no key").isEqualTo(400);
        assertThat(rangeReplay(key, endpoint, "k1", "{\"from\":\"2026-01-02T00:00:00Z\",\"to\":\"2026-01-01T00:00:00Z\"}").status())
                .as("from after to").isEqualTo(400);
        assertThat(rangeReplay(key, endpoint, "k2", "{\"to\":\"2026-01-01T00:00:00Z\"}").status()).as("no from").isEqualTo(400);
        assertThat(rangeReplay(key, endpoint, "k3", window("PENDING")).status()).as("not a finished status").isEqualTo(400);
        assertThat(rangeReplay(key, endpoint, "k4", null).status()).as("no body").isEqualTo(400);
        WebhookTestApp.Reply defaulted = rangeReplay(key, endpoint, "k5",
                "{\"from\":\"2026-01-01T00:00:00Z\",\"to\":\"2026-01-02T00:00:00Z\"}");
        assertThat(defaulted.json().get("status").asString()).isEqualTo("DEAD_LETTERED");

        String other = app.newTenant("range-checks-other");
        assertThat(rangeReplay(other, endpoint, "k6", body).status()).as("another tenant's endpoint").isEqualTo(404);
        assertThat(app.get("/v1/endpoints/" + endpoint + "/replays/" + first.json().get("id").asString(), other).status())
                .isEqualTo(404);
        assertThat(rangeReplay(key, UUID.randomUUID(), "k7", body).status()).isEqualTo(404);

        app.send("PATCH", "/v1/endpoints/" + endpoint, key, Map.of(), "{\"enabled\":false}");
        assertThat(rangeReplay(key, endpoint, "k8", body).status()).as("disabled endpoint").isEqualTo(409);
        assertThat(rangeReplay(key, endpoint, "same", body).status())
                .as("a repeat still finds the job it made").isEqualTo(202);
        app.send("DELETE", "/v1/endpoints/" + endpoint, key, Map.of(), null);
        assertThat(rangeReplay(key, endpoint, "k9", body).status()).as("deleted endpoint").isEqualTo(404);
    }

    @Test
    void aDeliveryRequeuedWhileTheBatchWaitsForItIsSkipped() throws Exception {
        String key = app.newTenant("range-requeue");
        String name = "range-requeue-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("a.b"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String original = awaitOnlyDelivery(key, event(key, "rq-1", "a.b"), "DEAD_LETTERED");
        app.receiver.setMode(name, TestReceiver.Mode.OK);

        String job;
        // A requeue in progress: its transaction has set the delivery back to PENDING and not yet committed.
        try (Connection requeue = app.context.getBean(DataSource.class).getConnection()) {
            requeue.setAutoCommit(false);
            try (PreparedStatement update = requeue.prepareStatement(
                    "UPDATE webhook.delivery SET status = 'PENDING', updated_at = now() WHERE id = CAST(? AS uuid)")) {
                update.setString(1, original);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            job = startedJob(key, endpoint, "racing");
            Thread.sleep(500);
            assertThat(job(key, endpoint, job).get("state").asString()).as("the batch waits for the delivery's lock")
                    .isEqualTo("RUNNING");
            requeue.commit();
        }

        JsonNode done = awaitJob(key, endpoint, job, "COMPLETED");
        assertThat(done.get("replayed").asInt()).isZero();
        assertThat(done.get("skipped").asInt()).as("it sees PENDING once it has the lock").isEqualTo(1);
        assertThat(replaysOf(original)).isZero();
    }

    @Test
    void twoRangeReplaysOfTheSameWindowReplayEachDeliveryOnce() throws Exception {
        String key = app.newTenant("range-two");
        String name = "range-two-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("a.b"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        String original = awaitOnlyDelivery(key, event(key, "two-1", "a.b"), "DEAD_LETTERED");
        app.receiver.setMode(name, TestReceiver.Mode.OK);

        String a;
        String b;
        // Hold the delivery so both jobs pick it as a candidate and then queue for its lock.
        try (Connection holder = app.context.getBean(DataSource.class).getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement(
                    "SELECT id FROM webhook.delivery WHERE id = CAST(? AS uuid) FOR UPDATE")) {
                lock.setString(1, original);
                lock.executeQuery().close();
            }
            a = startedJob(key, endpoint, "a");
            b = startedJob(key, endpoint, "b");
            Thread.sleep(500);
            assertThat(job(key, endpoint, a).get("state").asString()).isEqualTo("RUNNING");
            assertThat(job(key, endpoint, b).get("state").asString()).isEqualTo("RUNNING");
            holder.commit();
        }

        JsonNode doneA = awaitJob(key, endpoint, a, "COMPLETED");
        JsonNode doneB = awaitJob(key, endpoint, b, "COMPLETED");
        assertThat(doneA.get("replayed").asInt() + doneB.get("replayed").asInt()).isEqualTo(1);
        assertThat(doneA.get("skipped").asInt() + doneB.get("skipped").asInt())
                .as("the second sees the first's replay once it has the lock").isEqualTo(1);
        assertThat(replaysOf(original)).isEqualTo(1);
    }

    @Test
    void aBatchThatRunsAgainAfterItCommittedStartsAfterIt() {
        String key = app.newTenant("range-rerun");
        String name = "range-rerun-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("a.b"));
        List<String> originals = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            originals.add(awaitOnlyDelivery(key, event(key, "rerun-" + i, "a.b"), "DELIVERED"));
        }
        // DELIVERED, because a replay soon matches that status again: only the cursor keeps it from being re-picked.
        UUID job = insertJob(key, endpoint, DeliveryStatus.DELIVERED, Instant.now().plus(Duration.ofHours(1)));
        StepContext context = context(job);

        assertThat(step().execute(context)).as("a full batch of two").isInstanceOf(StepResult.Defer.class);
        for (String original : originals.subList(0, 2)) {
            awaitStatus(key, onlyReplayOf(original), "DELIVERED");
        }
        // As if the engine never recorded that result, the same step runs again.
        assertThat(step().execute(context)).isInstanceOf(StepResult.Completed.class);
        assertThat(step().execute(context)).isInstanceOf(StepResult.Completed.class);

        for (String original : originals) {
            assertThat(replaysOf(original)).as("replayed once: " + original).isEqualTo(1);
        }
        assertThat(stored(job, "replayed")).isEqualTo(3);
    }

    @Test
    void deliveriesCreatedAfterTheRequestAreNotReplayedEvenIfTheWindowReachesThem() {
        String key = app.newTenant("range-later");
        String name = "range-later-" + UUID.randomUUID();
        UUID endpoint = app.newReceiverEndpoint(key, name, List.of("a.b"));
        app.receiver.setMode(name, TestReceiver.Mode.FAIL);
        UUID job = insertJob(key, endpoint, DeliveryStatus.DEAD_LETTERED, Instant.now().plus(Duration.ofHours(1)));
        String later = awaitOnlyDelivery(key, event(key, "later-1", "a.b"), "DEAD_LETTERED");

        assertThat(step().execute(context(job))).isInstanceOf(StepResult.Completed.class);

        assertThat(replaysOf(later)).isZero();
        assertThat(stored(job, "replayed")).isZero();
    }

    @Test
    void aBatchThatThrowsMarksTheJobFailedOnlyWhenTheEngineGivesUp() {
        String key = app.newTenant("range-fail");
        UUID endpoint = app.newReceiverEndpoint(key, "range-fail-" + UUID.randomUUID(), List.of("a.b"));
        UUID job = insertJob(key, endpoint, DeliveryStatus.DEAD_LETTERED, Instant.now());
        app.jdbc.sql("UPDATE webhook.range_replay SET delivery_status = 'NOT_A_STATUS' WHERE id = :id").param("id", job).update();

        StepResult result = step().execute(context(job));

        assertThat(result).isInstanceOf(StepResult.Retry.class);
        StepResult.Retry retry = (StepResult.Retry) result;
        assertThat(retry.error()).contains("NOT_A_STATUS");
        TransactionTemplate transaction = new TransactionTemplate(app.context.getBean(PlatformTransactionManager.class));
        transaction.executeWithoutResult(s -> retry.hook().orElseThrow().onRecorded(Decision.RETRY_SCHEDULED));
        assertThat(state(job)).isEqualTo("RUNNING");
        transaction.executeWithoutResult(s -> retry.hook().orElseThrow().onRecorded(Decision.DEAD_LETTERED));
        assertThat(state(job)).isEqualTo("FAILED");

        UUID crashed = insertJob(key, endpoint, DeliveryStatus.DEAD_LETTERED, Instant.now());
        step().onAttemptsExhaustedWithoutResult(context(crashed));
        assertThat(state(crashed)).isEqualTo("FAILED");
    }

    private static RangeReplayStep step() {
        return app.context.getBean(RangeReplayStep.class);
    }

    private static StepContext context(UUID job) {
        return new StepContext(UUID.randomUUID(), RangeReplayStep.WORKFLOW_TYPE, 0, 1, RangeReplayStep.input(job), List.of());
    }

    /** A range replay row with no engine run: only a test runs its batches. */
    private static UUID insertJob(String key, UUID endpoint, DeliveryStatus status, Instant to) {
        UUID tenant = app.jdbc.sql("SELECT tenant_id FROM webhook.endpoint WHERE id = :id").param("id", endpoint)
                .query(UUID.class).single();
        UUID id = UUID.randomUUID();
        assertThat(app.context.getBean(RangeReplayRepository.class).insert(id, tenant, endpoint, "by-hand-" + id, status,
                Instant.now().minus(Duration.ofHours(1)), to)).isTrue();
        return id;
    }

    private static int stored(UUID job, String column) {
        return app.jdbc.sql("SELECT " + column + " FROM webhook.range_replay WHERE id = :id").param("id", job)
                .query(Integer.class).single();
    }

    private static String state(UUID job) {
        return app.jdbc.sql("SELECT state FROM webhook.range_replay WHERE id = :id").param("id", job)
                .query(String.class).single();
    }

    private static String event(String key, String idempotencyKey, String type) {
        WebhookTestApp.Reply reply = app.postEvent(key, idempotencyKey, type, "{\"n\":1}");
        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        return reply.json().get("event_id").asString();
    }

    /** A window from an hour ago to an hour ahead; the job itself stops at its own creation time. */
    private static String window(String status) {
        Instant now = Instant.now();
        return "{\"from\":\"" + now.minus(Duration.ofHours(1)) + "\",\"to\":\"" + now.plus(Duration.ofHours(1))
                + "\",\"status\":\"" + status + "\"}";
    }

    private static WebhookTestApp.Reply rangeReplay(String key, UUID endpoint, String idempotencyKey, String body) {
        Map<String, String> headers = idempotencyKey == null ? Map.of() : Map.of("Idempotency-Key", idempotencyKey);
        return app.send("POST", "/v1/endpoints/" + endpoint + "/replay", key, headers, body);
    }

    private static String startedJob(String key, UUID endpoint, String idempotencyKey) {
        WebhookTestApp.Reply reply = rangeReplay(key, endpoint, idempotencyKey, window("DEAD_LETTERED"));
        assertThat(reply.status()).as(reply.body()).isEqualTo(202);
        return reply.json().get("id").asString();
    }

    private static JsonNode job(String key, UUID endpoint, String id) {
        return app.get("/v1/endpoints/" + endpoint + "/replays/" + id, key).json();
    }

    private static JsonNode awaitJob(String key, UUID endpoint, String id, String state) {
        WebhookTestApp.await("range replay " + id + " to be " + state, WAIT,
                () -> state.equals(job(key, endpoint, id).get("state").asString()));
        return job(key, endpoint, id);
    }

    private static long replaysOf(String deliveryId) {
        return app.jdbc.sql("SELECT count(*) FROM webhook.delivery WHERE replay_of = CAST(:id AS uuid)")
                .param("id", deliveryId).query(Long.class).single();
    }

    private static String onlyReplayOf(String deliveryId) {
        return app.jdbc.sql("SELECT CAST(id AS text) FROM webhook.delivery WHERE replay_of = CAST(:id AS uuid)")
                .param("id", deliveryId).query(String.class).single();
    }

    private static String deliveryEvent(String deliveryId) {
        return app.jdbc.sql("SELECT CAST(event_id AS text) FROM webhook.delivery WHERE id = CAST(:id AS uuid)")
                .param("id", deliveryId).query(String.class).single();
    }

    private static void awaitStatus(String key, String deliveryId, String status) {
        WebhookTestApp.await("delivery " + deliveryId + " to reach " + status, WAIT,
                () -> status.equals(app.get("/v1/deliveries/" + deliveryId, key).json().get("status").asString()));
    }

    /** Waits for the event's one delivery to reach {@code status} and returns its ID. */
    private static String awaitOnlyDelivery(String key, String eventId, String status) {
        String[] id = new String[1];
        WebhookTestApp.await("delivery of " + eventId + " to reach " + status, WAIT, () -> {
            JsonNode delivery = app.get("/v1/events/" + eventId + "/deliveries", key).json().get(0);
            id[0] = delivery == null ? null : delivery.get("id").asString();
            return delivery != null && status.equals(delivery.get("status").asString());
        });
        return id[0];
    }
}
