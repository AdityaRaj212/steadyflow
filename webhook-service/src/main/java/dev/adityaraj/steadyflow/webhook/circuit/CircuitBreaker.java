package dev.adityaraj.steadyflow.webhook.circuit;

import java.time.Duration;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.random.RandomGenerator;

import dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.Circuit;
import dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.Gate;
import dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.State;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The shared per-endpoint circuit breaker (ADR 0012): {@link #before} runs before a delivery's HTTP call, with
 * no transaction open, and {@link #record} runs in the delivery's completion hook, inside the engine's fenced
 * transaction. So an outcome changes the circuit only if the engine records that outcome.
 *
 * <p>{@code steadyflow.circuit.transitions} (tags {@code from}, {@code to}) counts state changes once they are
 * committed (ADR 0026): one inside the engine's transaction is counted after it commits, so a rolled-back
 * outcome is never counted.
 */
public class CircuitBreaker {

    public static final String TRANSITIONS = "steadyflow.circuit.transitions";

    private static final Log log = LogFactory.getLog(CircuitBreaker.class);

    /** Whether to call the endpoint now. */
    public sealed interface Permission {
        /**
         * Call it. {@code probeToken} is set if this call is the probe. {@code healthy}: there was no failure
         * on record, so a success needs no write at all.
         */
        record Call(OptionalLong probeToken, boolean healthy) implements Permission {
        }

        /** Don't call it: defer the delivery to {@code until}. */
        record Defer(Instant until, String reason) implements Permission {
        }
    }

    private final CircuitRepository circuits;
    private final CircuitProperties settings;
    private final RandomGenerator random;
    private final MeterRegistry registry;

    public CircuitBreaker(CircuitRepository circuits, CircuitProperties settings, RandomGenerator random,
                          MeterRegistry registry) {
        this.circuits = circuits;
        this.settings = settings;
        this.random = random;
        this.registry = registry;
        // The transitions CircuitRules makes, registered up front so each series exists from the start at zero.
        transitions(State.CLOSED, State.OPEN);
        transitions(State.OPEN, State.HALF_OPEN);
        transitions(State.HALF_OPEN, State.CLOSED);
        transitions(State.HALF_OPEN, State.OPEN);
    }

    public Permission before(UUID endpointId, String ids) {
        CircuitRepository.Read read = circuits.find(endpointId);
        boolean healthy = read.circuit().map(c -> c.state() == CircuitRules.State.CLOSED && c.consecutiveFailures() == 0)
                .orElse(true);
        return switch (CircuitRules.gate(read.circuit(), read.now())) {
            case Gate.Proceed proceed -> new Permission.Call(OptionalLong.empty(), healthy);
            case Gate.Wait wait -> new Permission.Defer(wait.until().plus(jitter()),
                    "circuit " + read.circuit().orElseThrow().state());
            case Gate.ProbeDue due -> {
                OptionalLong token = circuits.claimProbe(endpointId, settings.probeLease());
                if (token.isEmpty()) {
                    yield new Permission.Defer(read.now().plus(jitter()), "another worker is probing");
                }
                log.info("circuit HALF_OPEN, this delivery is the probe: probe=" + token.getAsLong() + " " + ids);
                if (read.circuit().orElseThrow().state() == State.OPEN) {
                    // Not when re-claiming a lapsed probe, which leaves the circuit HALF_OPEN.
                    countAfterCommit(State.OPEN, State.HALF_OPEN);
                }
                yield new Permission.Call(token, false);
            }
        };
    }

    /**
     * Applies a call's outcome. Locks the endpoint's row, so outcomes for one endpoint are applied one at a time
     * and none is lost. Must run inside the engine's transaction (a completion hook).
     */
    public void record(UUID endpointId, Permission.Call call, Integer httpStatus, String ids) {
        boolean failed = CircuitRules.countsAsFailure(httpStatus);
        if (!failed && call.healthy() && call.probeToken().isEmpty()) {
            return;
        }
        if (failed) {
            circuits.insertIfMissing(endpointId);
        }
        CircuitRepository.Read locked = circuits.lock(endpointId);
        Circuit before = locked.circuit().orElseThrow();
        CircuitRules.next(locked.circuit(), failed, call.probeToken(), locked.now(), settings).ifPresent(after -> {
            circuits.save(endpointId, after);
            if (after.state() != before.state()) {
                log.info("circuit " + before.state() + " -> " + after.state()
                        + (after.openUntil() == null ? "" : " until " + after.openUntil()) + " " + ids);
                countAfterCommit(before.state(), after.state());
            }
        });
    }

    /** Counts now if no transaction is open (the probe claim commits by itself), else when the transaction commits. */
    private void countAfterCommit(State from, State to) {
        Counter counter = transitions(from, to);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            counter.increment();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                counter.increment();
            }
        });
    }

    private Counter transitions(State from, State to) {
        return Counter.builder(TRANSITIONS).tag("from", from.name()).tag("to", to.name())
                .description("Circuit state changes, counted once committed").register(registry);
    }

    private Duration jitter() {
        long nanos = settings.deferJitter().toNanos();
        return nanos == 0 ? Duration.ZERO : Duration.ofNanos(random.nextLong(nanos + 1));
    }
}
