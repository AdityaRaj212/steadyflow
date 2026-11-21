package dev.adityaraj.steadyflow.webhook.circuit;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The circuit breaker's state machine (ADR 0012) as pure functions, so every transition is unit-tested.
 * {@link CircuitBreaker} reads and writes the {@code endpoint_circuit} row around them.
 *
 * <pre>
 * CLOSED    --N consecutive failures-->      OPEN (for open-base)
 * OPEN      --open_until passed, one worker claims the probe--> HALF_OPEN
 * HALF_OPEN --probe succeeded-->             CLOSED
 * HALF_OPEN --probe failed-->                OPEN (twice as long, up to open-cap)
 * HALF_OPEN --probe claim lapsed-->          another worker may claim the probe
 * </pre>
 */
public final class CircuitRules {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    /** One endpoint's row. {@code openUntil} is null while CLOSED. */
    public record Circuit(State state, int consecutiveFailures, int openings, Instant openUntil, long probeToken) {
    }

    /** What to do before calling the endpoint. */
    public sealed interface Gate {
        /** Call it normally. */
        record Proceed() implements Gate {
        }

        /** The open period is over: try to claim the probe. */
        record ProbeDue() implements Gate {
        }

        /** Don't call it. Defer the delivery to {@code until} (plus jitter, added by the caller). */
        record Wait(Instant until) implements Gate {
        }
    }

    private CircuitRules() {
    }

    public static Gate gate(Optional<Circuit> row, Instant now) {
        if (row.isEmpty() || row.get().state() == State.CLOSED) {
            return new Gate.Proceed();
        }
        Circuit circuit = row.get();
        if (circuit.openUntil().isAfter(now)) {
            // OPEN: wait out the open period. HALF_OPEN: a probe is in flight, so check back shortly.
            return new Gate.Wait(circuit.state() == State.OPEN ? circuit.openUntil() : now);
        }
        return new Gate.ProbeDue();
    }

    /**
     * The row after a call's outcome is known, or empty if nothing changes (so nothing is written).
     *
     * @param failed     whether the outcome counts as a failure ({@link #countsAsFailure})
     * @param probeToken the token this call claimed as the probe, if it was one
     */
    public static Optional<Circuit> next(Optional<Circuit> row, boolean failed, OptionalLong probeToken, Instant now,
                                         CircuitProperties settings) {
        if (row.isEmpty()) {
            return failed ? next(Optional.of(new Circuit(State.CLOSED, 0, 0, null, 0)), true, probeToken, now, settings)
                    : Optional.empty();
        }
        Circuit c = row.get();
        if (c.state() == State.CLOSED) {
            if (!failed) {
                return c.consecutiveFailures() == 0 ? Optional.empty()
                        : Optional.of(new Circuit(State.CLOSED, 0, c.openings(), null, c.probeToken()));
            }
            int failures = c.consecutiveFailures() + 1;
            if (failures < settings.failureThreshold()) {
                return Optional.of(new Circuit(State.CLOSED, failures, c.openings(), null, c.probeToken()));
            }
            return Optional.of(new Circuit(State.OPEN, 0, 1, now.plus(openPeriod(0, settings)), c.probeToken()));
        }
        // OPEN or HALF_OPEN. Only the current probe decides; a call that started before the circuit opened,
        // or a probe whose claim another worker has since taken over, changes nothing.
        if (probeToken.isEmpty() || probeToken.getAsLong() != c.probeToken()) {
            return Optional.empty();
        }
        if (!failed) {
            return Optional.of(new Circuit(State.CLOSED, 0, 0, null, c.probeToken()));
        }
        return Optional.of(new Circuit(State.OPEN, 0, c.openings() + 1, now.plus(openPeriod(c.openings(), settings)),
                c.probeToken()));
    }

    /** {@code open-base x 2^previousOpenings}, capped at {@code open-cap}. Doubles step by step, so it can't overflow. */
    public static Duration openPeriod(int previousOpenings, CircuitProperties settings) {
        Duration period = settings.openBase();
        for (int i = 0; i < previousOpenings && period.compareTo(settings.openCap()) < 0; i++) {
            period = period.multipliedBy(2);
        }
        return period.compareTo(settings.openCap()) > 0 ? settings.openCap() : period;
    }

    /**
     * Whether an outcome says the endpoint is unhealthy: no response at all (a timeout or connection error),
     * a 5xx, or a 429. Any other response, even a 4xx, means the endpoint is up, so it doesn't count.
     *
     * @param httpStatus the response status, or null if there was no response
     */
    public static boolean countsAsFailure(Integer httpStatus) {
        return httpStatus == null || httpStatus >= 500 || httpStatus == 429;
    }
}
