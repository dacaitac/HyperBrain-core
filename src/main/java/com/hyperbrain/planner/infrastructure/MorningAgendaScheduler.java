package com.hyperbrain.planner.infrastructure;

import com.hyperbrain.planner.application.AgendaDeliveryService;
import com.hyperbrain.shared.features.FeaturesProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.UUID;

/**
 * Fires the morning agenda dispatch (HU-01b delivery slice). The trigger minute is dynamic — the
 * observed wake edge plus a lead offset, clamped by ±hysteresis — so a fixed cron cannot express it;
 * instead a short-cadence cron (matching the dispatch tolerance) polls {@link AgendaDeliveryService},
 * which decides whether the minute has arrived and guards against a second fire the same day.
 *
 * <p>Anchored to the configured zone so the wake-derived trigger is reasoned about in the user's local
 * day.
 */
@Component
@ConditionalOnProperty(name = "app.features.planner.morning-dispatch.enabled", havingValue = "true")
public class MorningAgendaScheduler {

    private final AgendaDeliveryService deliveryService;
    private final UUID defaultUserId;
    private final ZoneId zone;

    public MorningAgendaScheduler(
        AgendaDeliveryService deliveryService,
        @Value("${app.sync.default-user-id}") UUID defaultUserId,
        FeaturesProperties features
    ) {
        this.deliveryService = deliveryService;
        this.defaultUserId = defaultUserId;
        this.zone = features.planner().morningDispatch().zone();
    }

    @Scheduled(
        cron = "${app.features.planner.morning-dispatch.poll-cron}",
        zone = "${app.features.planner.morning-dispatch.zone}")
    public void poll() {
        deliveryService.dispatchIfDue(defaultUserId, zone, OffsetDateTime.now());
    }
}
