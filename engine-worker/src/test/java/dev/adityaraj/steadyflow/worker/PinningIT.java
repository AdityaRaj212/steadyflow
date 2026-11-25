package dev.adityaraj.steadyflow.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;

import dev.adityaraj.steadyflow.engine.Backoff;
import dev.adityaraj.steadyflow.engine.StepProcessor;
import dev.adityaraj.steadyflow.engine.WorkflowEngine;
import dev.adityaraj.steadyflow.engine.api.EngineSettings;
import dev.adityaraj.steadyflow.engine.api.RetryPolicy;
import dev.adityaraj.steadyflow.engine.api.StepDefinition;
import dev.adityaraj.steadyflow.engine.api.StepHandler;
import dev.adityaraj.steadyflow.engine.api.StepResult;
import dev.adityaraj.steadyflow.engine.api.WorkflowDefinition;
import dev.adityaraj.steadyflow.engine.api.WorkflowRegistry;
import dev.adityaraj.steadyflow.engine.testing.EngineTestDatabase;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * ADR 0015: on Java 21 a virtual thread that blocks inside {@code synchronized} pins its carrier thread
 * (fixed in JDK 24 by JEP 491). This drives two workers with far more steps in flight than the connection
 * pool has connections, so virtual threads queue inside HikariCP, and records JFR's
 * {@code jdk.VirtualThreadPinned} events while it does.
 *
 * <p>A control first pins a thread on purpose, to prove the recording would see pinning if it happened.
 * The check is only meaningful on JDK 21 to 23. On JDK 24 and later the control can't pin, so it is skipped
 * rather than giving a false pass.
 */
class PinningIT {

    private static final Duration LEASE = Duration.ofSeconds(10);
    private static final EngineSettings ENGINE = new EngineSettings(LEASE,
            new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 3), Duration.ofSeconds(10), Duration.ofSeconds(1));
    private static final WorkerSettings WORKER =
            new WorkerSettings(64, Duration.ofMillis(5), Duration.ofMillis(20), Duration.ofSeconds(5), Duration.ofSeconds(5));
    private static EngineTestDatabase db;

    @BeforeAll
    static void startDatabase() {
        db = new EngineTestDatabase();
    }

    @AfterAll
    static void stopDatabase() {
        db.close();
    }

    @Test
    void hikariAndTheJdbcDriverDoNotPinVirtualThreadsUnderLoad() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Runtime.version().feature() < 24,
                "virtual threads no longer pin on synchronized from JDK 24 (JEP 491)");
        List<RecordedEvent> pinned = Collections.synchronizedList(new ArrayList<>());
        try (RecordingStream recording = new RecordingStream()) {
            recording.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ZERO).withStackTrace();
            recording.onEvent("jdk.VirtualThreadPinned", pinned::add);
            recording.startAsync();

            pinOnPurpose();
            int mostThreadsWaiting = runLoad();

            recording.stop();
            assertThat(mostThreadsWaiting).as("virtual threads queued for a connection inside HikariCP").isPositive();
        }

        List<RecordedEvent> control = pinned.stream().filter(PinningIT::isControl).toList();
        List<RecordedEvent> others = pinned.stream().filter(e -> !isControl(e)).toList();
        assertThat(control).as("the recording saw the deliberate pin, so it can see pinning at all").isNotEmpty();
        assertThat(others).as("pinned virtual threads outside the control:%n%s", describe(others)).isEmpty();
    }

    private static void pinOnPurpose() throws InterruptedException {
        Object lock = new Object();
        Thread.ofVirtual().name("pinning-control").start(() -> {
            synchronized (lock) {
                try {
                    Thread.sleep(50);  // parks while holding a monitor: pins on JDK 21
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }).join();
    }

    /**
     * 400 two-step runs across two workers with 64 slots each, sharing a pool of 16 connections. Returns the
     * most threads seen waiting for a connection at once.
     */
    private static int runLoad() {
        StepHandler quick = c -> {
            Thread.sleep(5);
            return StepResult.completed(null);
        };
        WorkflowRegistry registry = new WorkflowRegistry(List.of(new WorkflowDefinition("load", List.of(
                new StepDefinition("a", quick, ENGINE.defaultRetryPolicy(), ENGINE.defaultExecutionTimeout()),
                new StepDefinition("b", quick, ENGINE.defaultRetryPolicy(), ENGINE.defaultExecutionTimeout())))));
        WorkflowEngine engine = db.engine(registry);
        int runs = 400;
        for (int i = 0; i < runs; i++) {
            engine.start("load", "k" + i + "-" + UUID.randomUUID(), "p" + (i % 8), "{}");
        }
        Worker w1 = worker("w1", registry);
        Worker w2 = worker("w2", registry);
        w1.start();
        w2.start();
        int mostWaiting = 0;
        try {
            Instant deadline = Instant.now().plusSeconds(60);
            Instant nextCheck = Instant.now();
            while (true) {
                mostWaiting = Math.max(mostWaiting, db.pool().getThreadsAwaitingConnection());
                if (Instant.now().isAfter(nextCheck)) {
                    if (db.jdbc.sql("SELECT count(*) FROM engine.workflow_run WHERE status <> 'COMPLETED'")
                            .query(Long.class).single() == 0) {
                        break;
                    }
                    nextCheck = Instant.now().plusMillis(100);
                }
                if (Instant.now().isAfter(deadline)) {
                    throw new AssertionError("load did not finish within 60 s");
                }
                Thread.sleep(1);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } finally {
            w1.stop();
            w2.stop();
        }
        System.out.println("PinningIT: most threads waiting for a connection at once: " + mostWaiting);
        return mostWaiting;
    }

    private static Worker worker(String id, WorkflowRegistry registry) {
        StepProcessor processor = new StepProcessor(registry, db.workflows, db.steps, db.tasks, db.transaction, ENGINE,
                new Backoff(new Random()), EngineTestDatabase.metrics(), id);
        return new Worker(id, db.tasks, processor, ENGINE, WORKER, EngineTestDatabase.metrics());
    }

    private static boolean isControl(RecordedEvent event) {
        return event.getStackTrace() != null && event.getStackTrace().getFrames().stream()
                .anyMatch(f -> f.getMethod().getType().getName().equals(PinningIT.class.getName()));
    }

    private static String describe(List<RecordedEvent> events) {
        return events.stream().limit(5).map(e -> e.getStackTrace() == null ? "(no stack trace)"
                : e.getStackTrace().getFrames().stream().limit(12).map(PinningIT::frame)
                        .collect(Collectors.joining("\n    ", "  at ", ""))).collect(Collectors.joining("\n---\n"));
    }

    private static String frame(RecordedFrame f) {
        return f.getMethod().getType().getName() + "." + f.getMethod().getName() + ":" + f.getLineNumber();
    }
}
