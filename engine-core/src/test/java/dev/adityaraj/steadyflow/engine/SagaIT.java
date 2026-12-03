package dev.adityaraj.steadyflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import dev.adityaraj.steadyflow.engine.api.CompensationContext;
import dev.adityaraj.steadyflow.engine.api.CompensationHandler;
import dev.adityaraj.steadyflow.engine.api.Decision;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepContext;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.StepStatus;
import dev.adityaraj.steadyflow.engine.api.TaskKind;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.api.WorkflowStatus;
import dev.adityaraj.steadyflow.engine.api.WorkflowView;
import dev.adityaraj.steadyflow.engine.internal.ClaimedTask;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Sagas (F-15, ADR 0007 and ADR 0032) against real PostgreSQL, shown with a trip booking: reserve a flight and a
 * hotel (each with an undo), send an email (no undo), then charge a card. The services are fakes in memory.
 */
class SagaIT {

    private static final RetryPolicy RETRY = new RetryPolicy(Duration.ofSeconds(10), Duration.ofMinutes(1), 3);
    /** More attempts than the steps get, so a test can tell which policy a compensation ran under. */
    private static final RetryPolicy UNDO_RETRY = new RetryPolicy(Duration.ofSeconds(10), Duration.ofMinutes(1), 5);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static EngineTestDatabase db;

    /** Every call the fake services received, in order. */
    private final List<String> calls = new CopyOnWriteArrayList<>();
    /** The decisions passed to hooks, in order. */
    private final List<Decision> hooked = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void startDatabase() {
        db = new EngineTestDatabase();
    }

    @AfterAll
    static void stopDatabase() {
        db.close();
    }

    @BeforeEach
    void reset() {
        db.reset();
    }

    @Test
    void aPermanentFailureUndoesTheCompletedStepsNewestFirstAndSkipsStepsWithoutAnUndo() {
        StepHandler declined = c -> {
            calls.add("charge-card");
            return StepResult.fail("card declined").withHook(hooked::add);
        };
        CompensationHandler cancelHotel = c -> {
            calls.add("cancel-hotel");
            return StepResult.completed(null).withHook(hooked::add);
        };
        WorkflowRegistry registry = trip(declined, cancelHotel);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        StepProcessor processor = db.processor(registry, "w1", EngineTestDatabase.SETTINGS, new EngineMetrics(meters));
        UUID id = db.engine(registry).start("trip", "k", "p", "{}").workflowId();

        assertThat(drain(processor)).containsExactly(Decision.COMPLETED, Decision.COMPLETED, Decision.COMPLETED,
                Decision.COMPENSATING, Decision.COMPENSATED, Decision.COMPENSATED);

        assertThat(calls).as("the charge failed, so it isn't undone; the email has no undo")
                .containsExactly("reserve-flight", "reserve-hotel", "send-email", "charge-card", "cancel-hotel", "cancel-flight");
        assertThat(hooked).as("hooks are told what the engine decided")
                .containsExactly(Decision.COMPENSATING, Decision.COMPENSATED);
        WorkflowView view = db.engine(registry).inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.COMPENSATED);
        assertThat(view.steps()).extracting(WorkflowView.StepView::status).containsExactly(
                StepStatus.COMPENSATED, StepStatus.COMPENSATED, StepStatus.COMPLETED, StepStatus.FAILED);
        assertThat(view.steps().get(3).lastError()).contains("card declined");
        assertThat(taskCount()).isZero();
        assertThat(meters.counter(EngineMetrics.COMPENSATING).count()).isEqualTo(1);
        assertThat(meters.counter(EngineMetrics.COMPENSATED).count()).isEqualTo(2);
        assertThat(meters.counter(EngineMetrics.DEAD_LETTERED).count()).isZero();
    }

    @Test
    void aCompensationSeesItsStepsOwnOutputAndHasItsOwnIdempotencyKey() {
        AtomicReference<CompensationContext> seen = new AtomicReference<>();
        WorkflowRegistry registry = trip(declined(), c -> {
            seen.set(c);
            return StepResult.completed(null);
        });
        UUID id = db.engine(registry).start("trip", "k", "p", "{\"traveller\":\"A\"}").workflowId();

        drain(db.processor(registry, "w1"));

        CompensationContext context = seen.get();
        assertThat(context.workflowId()).isEqualTo(id);
        assertThat(context.stepIndex()).isEqualTo(1);
        assertThat(context.attempt()).isEqualTo(1);
        assertThat(context.input()).contains("traveller");
        assertThat(context.stepOutput()).as("the hotel booking to cancel").contains("{\"hotel\": \"hotel-1\"}");
        assertThat(context.output(0)).contains("{\"flight\": \"flight-1\"}");
        assertThat(context.idempotencyKey()).isEqualTo(id + ":1:compensate");
    }

    @Test
    void aStepThatRunsOutOfRetriesIsCompensatedLikeAFail() {
        StepHandler unavailable = c -> {
            calls.add("charge-card");
            return StepResult.retry("HTTP 503");
        };
        WorkflowRegistry registry = trip(unavailable, cancel("hotel"));
        UUID id = db.engine(registry).start("trip", "k", "p", "{}").workflowId();

        assertThat(drain(db.processor(registry, "w1"))).containsExactly(
                Decision.COMPLETED, Decision.COMPLETED, Decision.COMPLETED,
                Decision.RETRY_SCHEDULED, Decision.RETRY_SCHEDULED, Decision.COMPENSATING,
                Decision.COMPENSATED, Decision.COMPENSATED);

        assertThat(calls.stream().filter("charge-card"::equals)).hasSize(RETRY.maxAttempts());
        assertThat(calls).endsWith("cancel-hotel", "cancel-flight");
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPENSATED);
    }

    @Test
    void aStepWhoseAttemptsNeverReportBackStartsCompensation() {
        // S-11 for a saga: the worker dies during every attempt of the charge, so it never returns a result.
        AtomicInteger chargeRuns = new AtomicInteger();
        StepHandler charge = new StepHandler() {
            @Override
            public StepResult execute(StepContext context) {
                chargeRuns.incrementAndGet();
                return StepResult.completed(null);
            }

            @Override
            public void onAttemptsExhaustedWithoutResult(StepContext context) {
                calls.add("charge-exhausted");
            }
        };
        WorkflowRegistry registry = trip(charge, cancel("hotel"));
        StepProcessor processor = db.processor(registry, "w1");
        UUID id = db.engine(registry).start("trip", "k", "p", "{}").workflowId();
        for (int step = 0; step < 3; step++) {
            assertThat(processor.process(claimOne("w1"))).contains(Decision.COMPLETED);
        }
        for (int attempt = 1; attempt <= RETRY.maxAttempts(); attempt++) {
            claimOne("crashing-worker-" + attempt);
            makeDue();
        }

        assertThat(processor.process(claimOne("w1"))).contains(Decision.COMPENSATING);

        assertThat(chargeRuns).as("over the limit, so the handler never runs").hasValue(0);
        assertThat(drain(processor)).containsExactly(Decision.COMPENSATED, Decision.COMPENSATED);
        assertThat(calls).endsWith("charge-exhausted", "cancel-hotel", "cancel-flight");
        WorkflowView view = db.engine(registry).inspect(id).orElseThrow();
        assertThat(view.status()).isEqualTo(WorkflowStatus.COMPENSATED);
        assertThat(view.steps().get(3).lastError()).hasValueSatisfying(e -> assertThat(e).contains("never reported"));
    }

    @Test
    void aStepThatThrowsOnItsLastAttemptStartsCompensationAndCallsTheNoResultCallback() {
        // ADR 0033: an exception is an attempt without a result, so the handler is told the engine gave up.
        StepHandler charge = new StepHandler() {
            @Override
            public StepResult execute(StepContext context) {
                calls.add("charge-card");
                throw new IllegalStateException("payment database unavailable");
            }

            @Override
            public void onAttemptsExhaustedWithoutResult(StepContext context) {
                calls.add("charge-exhausted");
            }
        };
        WorkflowRegistry registry = trip(charge, cancel("hotel"));
        UUID id = db.engine(registry).start("trip", "k", "p", "{}").workflowId();

        assertThat(drain(db.processor(registry, "w1"))).containsExactly(
                Decision.COMPLETED, Decision.COMPLETED, Decision.COMPLETED,
                Decision.RETRY_SCHEDULED, Decision.RETRY_SCHEDULED, Decision.COMPENSATING,
                Decision.COMPENSATED, Decision.COMPENSATED);

        assertThat(calls).endsWith("charge-card", "charge-exhausted", "cancel-hotel", "cancel-flight");
        assertThat(calls.stream().filter("charge-exhausted"::equals)).hasSize(1);
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPENSATED);
    }

    @Test
    void aFailureWithNothingToUndoIsDeadLetteredAsBefore() {
        StepHandler fail = c -> StepResult.fail("permanent");
        CompensationHandler neverCalled = c -> {
            calls.add("undo");
            return StepResult.completed(null);
        };
        WorkflowRegistry registry = new WorkflowRegistry(List.of(
                // The failed step itself has an undo, but it never completed, so it isn't undone.
                new WorkflowDefinition("first-fails", List.of(
                        new StepDefinition("a", fail, RETRY, TIMEOUT).withCompensation(neverCalled, UNDO_RETRY, TIMEOUT))),
                new WorkflowDefinition("no-undo-before", List.of(
                        new StepDefinition("a", c -> StepResult.completed(null), RETRY, TIMEOUT),
                        new StepDefinition("b", fail, RETRY, TIMEOUT),
                        new StepDefinition("c", c -> StepResult.completed(null), RETRY, TIMEOUT)
                                .withCompensation(neverCalled, UNDO_RETRY, TIMEOUT)))));
        UUID first = db.engine(registry).start("first-fails", "k1", "p", "{}").workflowId();
        UUID second = db.engine(registry).start("no-undo-before", "k2", "p", "{}").workflowId();

        assertThat(drain(db.processor(registry, "w1")))
                .containsExactlyInAnyOrder(Decision.DEAD_LETTERED, Decision.COMPLETED, Decision.DEAD_LETTERED);

        assertThat(calls).isEmpty();
        for (UUID id : List.of(first, second)) {
            assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);
        }
    }

    @Test
    void aCompensationRetriesUnderItsOwnPolicyAndItsAttemptsAreRecordedAsCompensations() {
        AtomicInteger cancelRuns = new AtomicInteger();
        CompensationHandler flakyCancel = c -> {
            // Fails 4 times: more than the steps' 3 attempts, within the compensation's 5.
            return cancelRuns.incrementAndGet() <= 4 ? StepResult.retry("hotel API 503") : StepResult.completed(null);
        };
        WorkflowRegistry registry = trip(declined(), flakyCancel);
        UUID id = db.engine(registry).start("trip", "k", "p", "{}").workflowId();

        assertThat(drain(db.processor(registry, "w1"))).containsExactly(
                Decision.COMPLETED, Decision.COMPLETED, Decision.COMPLETED, Decision.COMPENSATING,
                Decision.RETRY_SCHEDULED, Decision.RETRY_SCHEDULED, Decision.RETRY_SCHEDULED, Decision.RETRY_SCHEDULED,
                Decision.COMPENSATED, Decision.COMPENSATED);

        WorkflowView.StepView hotel = db.engine(registry).inspect(id).orElseThrow().steps().get(1);
        assertThat(hotel.status()).isEqualTo(StepStatus.COMPENSATED);
        assertThat(hotel.lastError()).as("cleared once the undo succeeded").isEmpty();
        assertThat(hotel.attempts()).extracting(WorkflowView.AttemptView::kind, WorkflowView.AttemptView::attempt,
                        a -> a.outcome().orElse(null))
                .as("the step's own attempt 1 and the compensation's attempts 1 to 5 don't collide")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(TaskKind.EXECUTE, 1, "COMPLETED"),
                        org.assertj.core.groups.Tuple.tuple(TaskKind.COMPENSATE, 1, "RETRY"),
                        org.assertj.core.groups.Tuple.tuple(TaskKind.COMPENSATE, 2, "RETRY"),
                        org.assertj.core.groups.Tuple.tuple(TaskKind.COMPENSATE, 3, "RETRY"),
                        org.assertj.core.groups.Tuple.tuple(TaskKind.COMPENSATE, 4, "RETRY"),
                        org.assertj.core.groups.Tuple.tuple(TaskKind.COMPENSATE, 5, "COMPLETED"));
    }

    @Test
    void aCompensationRetryWaitsForItsBackoff() {
        AtomicBoolean first = new AtomicBoolean(true);
        WorkflowRegistry registry = trip(declined(),
                c -> first.getAndSet(false) ? StepResult.retry("hotel API 503") : StepResult.completed(null));
        StepProcessor processor = db.processor(registry, "w1");
        db.engine(registry).start("trip", "k", "p", "{}");
        drainUntil(processor, Decision.COMPENSATING);

        ClaimedTask undo = claimOne("w1");
        assertThat(undo.kind()).isEqualTo(TaskKind.COMPENSATE);
        assertThat(undo.stepIndex()).isEqualTo(1);
        assertThat(processor.process(undo)).contains(Decision.RETRY_SCHEDULED);

        double dueInSeconds = db.jdbc.sql("SELECT extract(epoch FROM run_at - now()) FROM engine.task")
                .query(Double.class).single();
        assertThat(dueInSeconds).as("full jitter in [0, base]").isBetween(-1.0, 10.0);
        assertThat(db.jdbc.sql("SELECT kind FROM engine.task").query(String.class).single()).isEqualTo("COMPENSATE");
    }

    @Test
    void aFailedCompensationDeadLettersTheRunAndRequeueResumesAtThatStep() {
        AtomicBoolean fixed = new AtomicBoolean();
        CompensationHandler cancelHotel = c -> {
            calls.add("cancel-hotel");
            return fixed.get() ? StepResult.completed(null) : StepResult.fail("booking not found by the hotel API");
        };
        WorkflowRegistry registry = trip(declined(), cancelHotel);
        WorkflowEngine engine = db.engine(registry);
        StepProcessor processor = db.processor(registry, "w1");
        UUID id = engine.start("trip", "k", "p", "{}").workflowId();

        assertThat(drain(processor)).endsWith(Decision.COMPENSATING, Decision.DEAD_LETTERED);

        WorkflowView dead = engine.inspect(id).orElseThrow();
        assertThat(dead.status()).isEqualTo(WorkflowStatus.DEAD_LETTERED);
        assertThat(dead.currentStep()).isEqualTo(1);
        assertThat(dead.steps()).extracting(WorkflowView.StepView::status).containsExactly(
                StepStatus.COMPLETED, StepStatus.COMPENSATION_FAILED, StepStatus.COMPLETED, StepStatus.FAILED);
        assertThat(dead.steps().get(1).lastError()).contains("booking not found by the hotel API");
        assertThat(calls).as("a half-undone saga stops for a human").doesNotContain("cancel-flight");

        calls.clear();
        fixed.set(true);
        assertThat(engine.requeue(id)).isEqualTo(WorkflowEngine.RequeueResult.REQUEUED);
        assertThat(engine.requeue(id)).isEqualTo(WorkflowEngine.RequeueResult.NOT_DEAD_LETTERED);

        assertThat(engine.inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPENSATING);
        assertThat(drain(processor)).containsExactly(Decision.COMPENSATED, Decision.COMPENSATED);
        assertThat(calls).as("resumes the undo; no step runs again").containsExactly("cancel-hotel", "cancel-flight");
        WorkflowView done = engine.inspect(id).orElseThrow();
        assertThat(done.status()).isEqualTo(WorkflowStatus.COMPENSATED);
        assertThat(done.steps().get(1).attempts()).filteredOn(a -> a.kind() == TaskKind.COMPENSATE)
                .extracting(WorkflowView.AttemptView::attempt).as("attempt numbers carry on (ADR 0022)")
                .containsExactly(1, 2);
    }

    @Test
    void aCompensationWhoseLeaseWasLostIsFencedAndItsRerunIsHarmless() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger cancelRuns = new AtomicInteger();
        Set<String> hotelCancellations = ConcurrentHashMap.newKeySet();
        CompensationHandler cancelHotel = c -> {
            calls.add("cancel-hotel");
            hotelCancellations.add(c.idempotencyKey());  // the hotel drops a repeat by its key
            if (cancelRuns.incrementAndGet() == 1) {
                entered.countDown();
                release.await();  // the first worker stalls after the hotel cancelled
            }
            return StepResult.completed(null);
        };
        WorkflowRegistry registry = trip(declined(), cancelHotel);
        UUID id = db.engine(registry).start("trip", "k", "p", "{}").workflowId();
        drainUntil(db.processor(registry, "w1"), Decision.COMPENSATING);

        ClaimedTask stalled = claimOne("slow");
        CompletableFuture<Optional<Decision>> slow =
                CompletableFuture.supplyAsync(() -> db.processor(registry, "slow").process(stalled));
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        makeDue();  // the slow worker's lease expires
        assertThat(db.processor(registry, "fast").process(claimOne("fast"))).contains(Decision.COMPENSATED);
        release.countDown();

        assertThat(slow.get(10, TimeUnit.SECONDS)).as("its late result is rejected by the fence").isEmpty();
        assertThat(cancelRuns).as("at-least-once: the undo ran twice").hasValue(2);
        assertThat(hotelCancellations).as("but the hotel saw one key").hasSize(1);
        assertThat(db.jdbc.sql("SELECT step_index FROM engine.task WHERE kind = 'COMPENSATE'").query(Integer.class).list())
                .as("the next undo was scheduled once").containsExactly(0);
        assertThat(drain(db.processor(registry, "fast"))).containsExactly(Decision.COMPENSATED);
        assertThat(db.engine(registry).inspect(id).orElseThrow().status()).isEqualTo(WorkflowStatus.COMPENSATED);
    }

    @Test
    void manyWorkersCompensateManySagasOnlyForCompletedStepsNewestFirst() throws Exception {
        // Invariant 5, under concurrency. Steps 0, 1 and 3 have an undo; 2 and 4 don't. Saga i fails at step i % 5.
        int sagas = 60;
        Map<UUID, List<String>> events = new ConcurrentHashMap<>();
        StepHandler step = c -> {
            List<String> log = events.computeIfAbsent(c.workflowId(), k -> Collections.synchronizedList(new ArrayList<>()));
            if (c.input().equals("{\"failAt\": " + c.stepIndex() + "}")) {
                log.add("fail:" + c.stepIndex());
                return StepResult.fail("step " + c.stepIndex() + " fails");
            }
            log.add("do:" + c.stepIndex());
            return StepResult.completed(null);
        };
        CompensationHandler undo = c -> {
            events.get(c.workflowId()).add("undo:" + c.stepIndex());
            return StepResult.completed(null);
        };
        List<StepDefinition> steps = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            StepDefinition definition = new StepDefinition("s" + i, step, RETRY, TIMEOUT);
            steps.add(i == 2 || i == 4 ? definition : definition.withCompensation(undo, UNDO_RETRY, TIMEOUT));
        }
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("chain", steps)));
        Map<UUID, Integer> failAt = new ConcurrentHashMap<>();
        for (int i = 0; i < sagas; i++) {
            UUID id = db.engine(registry).start("chain", "k" + i, "tenant-" + i % 7, "{\"failAt\": " + i % 5 + "}").workflowId();
            failAt.put(id, i % 5);
        }

        int workers = 8;
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            List<Future<?>> running = new ArrayList<>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            for (int w = 0; w < workers; w++) {
                String workerId = "w" + w;
                running.add(pool.submit(() -> {
                    FairClaimer claimer = new FairClaimer(db.tasks, workerId, EngineTestDatabase.metrics());
                    StepProcessor processor = db.processor(registry, workerId);
                    while (openRuns() > 0 && System.nanoTime() < deadline) {
                        for (ClaimedTask task : claimer.claim(4, Duration.ofMinutes(1))) {
                            processor.process(task);
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> worker : running) {
                worker.get();
            }
        }

        assertThat(openRuns()).isZero();
        for (Map.Entry<UUID, Integer> saga : failAt.entrySet()) {
            int failed = saga.getValue();
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < failed; i++) {
                expected.add("do:" + i);
            }
            expected.add("fail:" + failed);
            for (int i = failed - 1; i >= 0; i--) {
                if (i != 2 && i != 4) {
                    expected.add("undo:" + i);
                }
            }
            assertThat(events.get(saga.getKey())).as("saga failing at step %d", failed).containsExactlyElementsOf(expected);
            WorkflowStatus status = db.engine(registry).inspect(saga.getKey()).orElseThrow().status();
            assertThat(status).isEqualTo(failed == 0 ? WorkflowStatus.DEAD_LETTERED : WorkflowStatus.COMPENSATED);
        }
        assertThat(taskCount()).isZero();
    }

    // The trip booking.

    private WorkflowRegistry trip(StepHandler charge, CompensationHandler cancelHotel) {
        return new WorkflowRegistry(List.of(new WorkflowDefinition("trip", List.of(
                new StepDefinition("reserve-flight", reserve("flight"), RETRY, TIMEOUT)
                        .withCompensation(cancel("flight"), UNDO_RETRY, TIMEOUT),
                new StepDefinition("reserve-hotel", reserve("hotel"), RETRY, TIMEOUT)
                        .withCompensation(cancelHotel, UNDO_RETRY, TIMEOUT),
                new StepDefinition("send-email", c -> {
                    calls.add("send-email");
                    return StepResult.completed(null);
                }, RETRY, TIMEOUT),
                new StepDefinition("charge-card", charge, RETRY, TIMEOUT)))));
    }

    private StepHandler reserve(String what) {
        return c -> {
            calls.add("reserve-" + what);
            return StepResult.completed("{\"" + what + "\": \"" + what + "-1\"}");
        };
    }

    private CompensationHandler cancel(String what) {
        return c -> {
            calls.add("cancel-" + what);
            return StepResult.completed(null);
        };
    }

    private StepHandler declined() {
        return c -> {
            calls.add("charge-card");
            return StepResult.fail("card declined");
        };
    }

    // Driving tasks by hand.

    /** Processes tasks one at a time, each made due at once, until none is left. Returns the decisions. */
    private static List<Decision> drain(StepProcessor processor) {
        List<Decision> decisions = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            makeDue();
            List<ClaimedTask> claimed = db.tasks.claim("w1", 1, Duration.ofMinutes(1));
            if (claimed.isEmpty()) {
                return decisions;
            }
            processor.process(claimed.getFirst()).ifPresent(decisions::add);
        }
        throw new AssertionError("still draining after 100 tasks: " + decisions);
    }

    /** Processes tasks until one is recorded with {@code last}, and leaves the rest queued. */
    private static void drainUntil(StepProcessor processor, Decision last) {
        for (int i = 0; i < 100; i++) {
            makeDue();
            if (processor.process(claimOne("w1")).orElseThrow() == last) {
                return;
            }
        }
        throw new AssertionError("no " + last + " after 100 tasks");
    }

    private static ClaimedTask claimOne(String worker) {
        List<ClaimedTask> claimed = db.tasks.claim(worker, 1, Duration.ofMinutes(1));
        assertThat(claimed).hasSize(1);
        return claimed.getFirst();
    }

    private static void makeDue() {
        db.jdbc.sql("UPDATE engine.task SET run_at = now()").update();
    }

    private static long taskCount() {
        return db.jdbc.sql("SELECT count(*) FROM engine.task").query(Long.class).single();
    }

    private static long openRuns() {
        return db.jdbc.sql("SELECT count(*) FROM engine.workflow_run WHERE status IN ('RUNNING', 'COMPENSATING')")
                .query(Long.class).single();
    }
}
