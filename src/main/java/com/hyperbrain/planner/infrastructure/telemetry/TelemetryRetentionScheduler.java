package com.hyperbrain.planner.infrastructure.telemetry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Triggers the raw telemetry retention sweep (ADR-016). Separated from
 * {@link TelemetryRetentionService} so integration tests can drive {@code purgeExpired()} directly.
 */
@Component
@ConditionalOnProperty(name = "app.features.telemetry.retention.enabled", havingValue = "true")
class TelemetryRetentionScheduler {

    private final TelemetryRetentionService retentionService;

    TelemetryRetentionScheduler(TelemetryRetentionService retentionService) {
        this.retentionService = retentionService;
    }

    @Scheduled(
        cron = "${app.features.telemetry.retention.cron}",
        zone = "${app.features.telemetry.retention.zone}")
    public void purge() {
        retentionService.purgeExpired();
    }
}
