package com.hyperbrain.shared.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Backup trigger of the {@link OutboxWorker}: recovers the events a dropped LISTEN/NOTIFY connection
 * did not announce.
 */
@Component
@ConditionalOnProperty(name = "app.features.sync.outbox-relay.enabled", havingValue = "true")
public class OutboxScheduler {

    private final OutboxWorker worker;

    public OutboxScheduler(OutboxWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${app.features.sync.outbox-relay.poll-interval-ms}")
    public void poll() {
        worker.drainBatch();
    }
}
