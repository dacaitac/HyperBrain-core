package com.hyperbrain.shared.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Fires the outbox purge. Separate from the relay: events are delivered whether or not old ones are kept. */
@Component
@ConditionalOnProperty(name = "app.features.maintenance.outbox-purge.enabled", havingValue = "true")
public class OutboxPurgeScheduler {

    private final OutboxPurgeService purgeService;

    public OutboxPurgeScheduler(OutboxPurgeService purgeService) {
        this.purgeService = purgeService;
    }

    @Scheduled(
        cron = "${app.features.maintenance.outbox-purge.cron}",
        zone = "${app.features.maintenance.outbox-purge.zone}")
    public void purge() {
        purgeService.purgeExpired();
    }
}
