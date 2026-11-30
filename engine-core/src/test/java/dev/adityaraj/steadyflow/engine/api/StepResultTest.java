package dev.adityaraj.steadyflow.engine.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class StepResultTest {

    @Test
    void deferNowCarriesNoTimeSoTheEngineUsesTheDatabaseClock() {
        assertThat(StepResult.deferNow().until()).isEmpty();
    }

    @Test
    void deferCarriesItsTime() {
        Instant later = Instant.parse("2026-12-01T00:00:00Z");
        assertThat(StepResult.defer(later).until()).contains(later);
    }
}
