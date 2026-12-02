package dev.adityaraj.steadyflow.webhook.circuit;

import static dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.State.CLOSED;
import static dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.State.HALF_OPEN;
import static dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.State.OPEN;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;
import java.util.stream.IntStream;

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
            assertThat(CircuitRules.gate(Optional.empty(), NOW, SETTINGS)).isEqualTo(new Gate.Proceed());
            assertThat(CircuitRules.gate(Optional.of(closed(2)), NOW, SETTINGS)).isEqualTo(new Gate.Proceed());
        }

        @Test
        void anOpenCircuitHoldsADeliveryUntilARandomTimeInTheOpenPeriodAfterItEnds() {
            // ADR 0030: held deliveries are spread over the next open period, so they don't come due together.
            Instant until = NOW.plusSeconds(20);
            assertThat(CircuitRules.gate(Optional.of(new Circuit(OPEN, 0, 1, until, 4)), NOW, SETTINGS))
                    .isEqualTo(new Gate.Wait(until, Duration.ofSeconds(30)));
        }

        @ParameterizedTest(name = "opened {0} times: spread over {1}s")
        @CsvSource({"1, 30", "2, 60", "3, 120", "4, 240", "9, 240"})
        void theSpreadIsTheCurrentOpenPeriodWhichDoublesWithEachFailedProbe(int openings, long seconds) {
            Instant until = NOW.plusSeconds(20);
            assertThat(CircuitRules.gate(Optional.of(new Circuit(OPEN, 0, openings, until, 4)), NOW, SETTINGS))
                    .isEqualTo(new Gate.Wait(until, Duration.ofSeconds(seconds)));
        }

        @Test
        void anOpenCircuitWhosePeriodHasEndedIsDueAProbe() {
            assertThat(CircuitRules.gate(Optional.of(new Circuit(OPEN, 0, 1, NOW, 4)), NOW, SETTINGS)).isEqualTo(new Gate.ProbeDue());
        }

        @Test
        void whileAProbeIsInFlightOthersWaitBriefly() {
            Circuit probing = new Circuit(HALF_OPEN, 0, 1, NOW.plusSeconds(25), 5);
            assertThat(CircuitRules.gate(Optional.of(probing), NOW, SETTINGS))
                    .isEqualTo(new Gate.Wait(NOW, SETTINGS.deferJitter()));
        }

        @Test
        void aProbeWhoseClaimLapsedCanBeTakenOver() {
            // The probing worker died: its claim (open_until) has passed, so another worker may probe.
            Circuit abandoned = new Circuit(HALF_OPEN, 0, 1, NOW.minusSeconds(1), 5);
            assertThat(CircuitRules.gate(Optional.of(abandoned), NOW, SETTINGS)).isEqualTo(new Gate.ProbeDue());
        }
    }

    @Nested
    class WhenAHeldDeliveryComesBack {

        private final Gate.Wait wait = new Gate.Wait(NOW, Duration.ofSeconds(30));

        @Test
        void itIsAtARandomTimeWithinTheWindowSpreadAcrossAllOfIt() {
            RandomGenerator random = new SplittableRandom(42);
            List<Instant> times = IntStream.range(0, 1_000).mapToObj(i -> wait.pick(random)).toList();

            assertThat(times).allSatisfy(t -> assertThat(t).isBetween(NOW, NOW.plusSeconds(30)));
            assertThat(times).as("some in the window's first quarter").anyMatch(t -> t.isBefore(NOW.plusMillis(7_500)));
            assertThat(times).as("some in its last quarter").anyMatch(t -> t.isAfter(NOW.plusMillis(22_500)));
        }

        @Test
        void aZeroSpreadIsTheStartOfTheWindow() {
            assertThat(new Gate.Wait(NOW, Duration.ZERO).pick(new SplittableRandom(42))).isEqualTo(NOW);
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
