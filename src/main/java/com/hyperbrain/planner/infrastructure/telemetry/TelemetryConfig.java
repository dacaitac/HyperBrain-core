package com.hyperbrain.planner.infrastructure.telemetry;

import com.hyperbrain.planner.domain.model.SleepScoreConfig;
import com.hyperbrain.planner.domain.service.SleepScoreCalculator;
import com.hyperbrain.shared.features.FeaturesProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the framework-free telemetry domain services as Spring beans (ADR-016), keeping the
 * {@code planner.domain} package free of framework annotations. The {@link SleepScoreCalculator} is
 * calibrated from {@code telemetry.sleep-score} in {@code features.yml}.
 */
@Configuration
class TelemetryConfig {

    @Bean
    SleepScoreCalculator sleepScoreCalculator(FeaturesProperties features) {
        return new SleepScoreCalculator(sleepScoreConfig(features.telemetry().sleepScore()));
    }

    static SleepScoreConfig sleepScoreConfig(FeaturesProperties.SleepScore score) {
        FeaturesProperties.SleepScore.Weights weights = score.weights();
        FeaturesProperties.SleepScore.DurationHours hours = score.durationHours();
        FeaturesProperties.SleepScore.Band deep = score.deepBand();
        FeaturesProperties.SleepScore.Band rem = score.remBand();
        return new SleepScoreConfig(
            weights.duration(), weights.efficiency(), weights.deep(), weights.rem(), weights.waso(),
            hours.zeroFloor(), hours.fullLower(), hours.plateauUpper(), hours.oversleepSlopePerHour(),
            score.efficiency().zero(), score.efficiency().full(),
            deep.zeroLow(), deep.fullLow(), deep.fullHigh(), deep.zeroHigh(),
            rem.zeroLow(), rem.fullLow(), rem.fullHigh(), rem.zeroHigh(),
            score.wasoMinutes().fullMax(), score.wasoMinutes().zero());
    }
}
