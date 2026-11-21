package dev.adityaraj.steadyflow.webhook.circuit;

import java.time.Duration;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.random.RandomGenerator;

import dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.Circuit;
import dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.Gate;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * The shared per-endpoint circuit breaker (ADR 0012): {@link #before} runs before a delivery's HTTP call, with
 * no transaction open, and {@link #record} runs in the delivery's completion hook, inside the engine's fenced
 * transaction. So an outcome changes the circuit only if the engine records that outcome.
 */
public class CircuitBreaker {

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

    public CircuitBreaker(CircuitRepository circuits, CircuitProperties settings, RandomGenerator random) {
        this.circuits = circuits;
        this.settings = settings;
        this.random = random;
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
            }
        });
    }

    private Duration jitter() {
        long nanos = settings.deferJitter().toNanos();
        return nanos == 0 ? Duration.ZERO : Duration.ofNanos(random.nextLong(nanos + 1));
    }
}
