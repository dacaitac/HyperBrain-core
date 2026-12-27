package com.hyperbrain.planner.infrastructure;

import com.hyperbrain.planner.application.DailyAdherenceRollupService;
import com.hyperbrain.shared.features.FeaturesProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

/**
 * Fires the H0 daily adherence rollup (#17) over the previous local day. Runs early (before the
 * wake-triggered morning dispatch), so the day is fully settled — the DR-08 expiry sweep has closed
 * yesterday's open blocks — and the ritual proxy ({@code lastFiredDay}) still points at yesterday.
 *
 * <p>Thin, so tests can drive the rollup itself deterministically.
 */
@Component
@ConditionalOnProperty(name = "app.features.planner.adherence-rollup.enabled", havingValue = "true")
public class DailyAdherenceRollupScheduler {

    private final DailyAdherenceRollupService rollupService;
    private final UUID defaultUserId;
    private final ZoneId zone;

    public DailyAdherenceRollupScheduler(
        DailyAdherenceRollupService rollupService,
        @Value("${app.sync.default-user-id}") UUID defaultUserId,
        FeaturesProperties features
    ) {
        this.rollupService = rollupService;
        this.defaultUserId = defaultUserId;
        this.zone = features.planner().adherenceRollup().zone();
    }

    @Scheduled(
        cron = "${app.features.planner.adherence-rollup.cron}",
        zone = "${app.features.planner.adherence-rollup.zone}")
    public void rollupPreviousDay() {
        rollupService.rollup(defaultUserId, LocalDate.now(zone).minusDays(1));
    }
}
