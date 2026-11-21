package dev.adityaraj.steadyflow.webhook.circuit;

import static dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.State.CLOSED;
import static dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.State.HALF_OPEN;
import static dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.State.OPEN;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

import dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.Circuit;
import dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.Gate;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The circuit breaker's state machine (ADR 0012), without a database: what to do before a call, and after it. */
class CircuitRulesTest {

    private static final Instant NOW = Instant.parse("2026-11-20T12:00:00Z");
    private static final CircuitProperties SETTINGS =
            new CircuitProperties(3, Duration.ofSeconds(30), Duration.ofMinutes(4), Duration.ofSeconds(30), Duration.ofSeconds(5));
    private static final OptionalLong NOT_A_PROBE = OptionalLong.empty();

    @Nested
    class BeforeACall {

        @Test
        void anEndpointWithNoCircuitRowOrAClosedOneIsCalled() {
            assertThat(CircuitRules.gate(Optional.empty(), NOW)).isEqualTo(new Gate.Proceed());
            assertThat(CircuitRules.gate(Optional.of(closed(2)), NOW)).isEqualTo(new Gate.Proceed());
        }

        @Test
        void anOpenCircuitWaitsUntilItsOpenPeriodEnds() {
            Instant until = NOW.plusSeconds(20);
            assertThat(CircuitRules.gate(Optional.of(new Circuit(OPEN, 0, 1, until, 4)), NOW)).isEqualTo(new Gate.Wait(until));
        }

        @Test
        void anOpenCircuitWhosePeriodHasEndedIsDueAProbe() {
            assertThat(CircuitRules.gate(Optional.of(new Circuit(OPEN, 0, 1, NOW, 4)), NOW)).isEqualTo(new Gate.ProbeDue());
        }

        @Test
        void whileAProbeIsInFlightOthersWaitBriefly() {
            Circuit probing = new Circuit(HALF_OPEN, 0, 1, NOW.plusSeconds(25), 5);
            assertThat(CircuitRules.gate(Optional.of(probing), NOW)).isEqualTo(new Gate.Wait(NOW));
        }

        @Test
        void aProbeWhoseClaimLapsedCanBeTakenOver() {
            // The probing worker died: its claim (open_until) has passed, so another worker may probe.
            Circuit abandoned = new Circuit(HALF_OPEN, 0, 1, NOW.minusSeconds(1), 5);
            assertThat(CircuitRules.gate(Optional.of(abandoned), NOW)).isEqualTo(new Gate.ProbeDue());
        }
    }

    @Nested
    class AfterACall {

        @Test
        void aHealthyEndpointNeverWrites() {
            assertThat(CircuitRules.next(Optional.empty(), false, NOT_A_PROBE, NOW, SETTINGS)).isEmpty();
            assertThat(CircuitRules.next(Optional.of(closed(0)), false, NOT_A_PROBE, NOW, SETTINGS)).isEmpty();
        }

        @Test
        void aSuccessResetsTheFailureCount() {
            assertThat(CircuitRules.next(Optional.of(closed(2)), false, NOT_A_PROBE, NOW, SETTINGS)).contains(closed(0));
        }

        @Test
        void failuresBelowTheThresholdCount() {
            assertThat(CircuitRules.next(Optional.empty(), true, NOT_A_PROBE, NOW, SETTINGS)).contains(closed(1));
            assertThat(CircuitRules.next(Optional.of(closed(1)), true, NOT_A_PROBE, NOW, SETTINGS)).contains(closed(2));
        }

        @Test
        void theThresholdthFailureOpensTheCircuitForTheBasePeriod() {
            assertThat(CircuitRules.next(Optional.of(closed(2)), true, NOT_A_PROBE, NOW, SETTINGS))
                    .contains(new Circuit(OPEN, 0, 1, NOW.plusSeconds(30), 0));
        }

        @Test
        void aSuccessfulProbeClosesTheCircuit() {
            Circuit probing = new Circuit(HALF_OPEN, 0, 2, NOW.plusSeconds(10), 7);
            assertThat(CircuitRules.next(Optional.of(probing), false, OptionalLong.of(7), NOW, SETTINGS))
                    .contains(new Circuit(CLOSED, 0, 0, null, 7));
        }

        @Test
        void aFailedProbeReopensForTwiceAsLong() {
            Circuit probing = new Circuit(HALF_OPEN, 0, 1, NOW.plusSeconds(10), 7);
            assertThat(CircuitRules.next(Optional.of(probing), true, OptionalLong.of(7), NOW, SETTINGS))
                    .contains(new Circuit(OPEN, 0, 2, NOW.plusSeconds(60), 7));
        }

        @Test
        void aStaleProbeChangesNothing() {
            // Our probe's claim lapsed and another worker's probe (token 8) now owns the circuit.
            Circuit probing = new Circuit(HALF_OPEN, 0, 1, NOW.plusSeconds(10), 8);
            assertThat(CircuitRules.next(Optional.of(probing), false, OptionalLong.of(7), NOW, SETTINGS)).isEmpty();
            assertThat(CircuitRules.next(Optional.of(probing), true, OptionalLong.of(7), NOW, SETTINGS)).isEmpty();
        }

        @Test
        void aRequestThatStartedBeforeTheCircuitOpenedChangesNothing() {
            Circuit open = new Circuit(OPEN, 0, 1, NOW.plusSeconds(10), 3);
            assertThat(CircuitRules.next(Optional.of(open), false, NOT_A_PROBE, NOW, SETTINGS)).isEmpty();
            assertThat(CircuitRules.next(Optional.of(open), true, NOT_A_PROBE, NOW, SETTINGS)).isEmpty();
        }
    }

    @ParameterizedTest(name = "after {0} openings the circuit stays open {1}s")
    @CsvSource({"0, 30", "1, 60", "2, 120", "3, 240", "4, 240", "60, 240", "2147483647, 240"})
    void theOpenPeriodDoublesUpToTheCap(int previousOpenings, long seconds) {
        assertThat(CircuitRules.openPeriod(previousOpenings, SETTINGS)).isEqualTo(Duration.ofSeconds(seconds));
    }

    @ParameterizedTest(name = "HTTP {0} counts as a failure: {1}")
    @CsvSource({"200, false", "204, false", "301, false", "400, false", "404, false", "410, false",
            "429, true", "500, true", "502, true", "503, true", "504, true"})
    void timeoutsConnectionErrors5xxAnd429CountOtherResponsesMeanTheEndpointIsUp(int status, boolean failure) {
        assertThat(CircuitRules.countsAsFailure(status)).isEqualTo(failure);
    }

    @Test
    void noResponseAtAllCountsAsAFailure() {
        assertThat(CircuitRules.countsAsFailure(null)).isTrue();
    }

    private static Circuit closed(int failures) {
        return new Circuit(CLOSED, failures, 0, null, 0);
    }
}
