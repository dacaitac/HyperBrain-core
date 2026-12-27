package com.hyperbrain.planner.infrastructure.telemetry;

import com.hyperbrain.planner.domain.model.SleepScoreConfig;
import com.hyperbrain.support.TestFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TelemetryConfig: the calibration of the sleep score")
class TelemetryConfigTest {

    @Test
    @DisplayName("the shipped calibration is the one the domain sanctions")
    void shipped_calibration_matches_the_domain_defaults() {
        assertThat(TelemetryConfig.sleepScoreConfig(TestFeatures.shipped().telemetry().sleepScore()))
            .usingRecursiveComparison()
            .isEqualTo(SleepScoreConfig.defaults());
    }
}
