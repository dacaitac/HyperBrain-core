package com.hyperbrain.sync.infrastructure;

import com.hyperbrain.sync.application.FinanceSyncService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fires the finance reconciliation. A pass is bound by Notion's rate limit and takes a while, so it
 * runs on its own virtual thread instead of holding the scheduler the outbox poll also uses.
 */
@Component
@ConditionalOnProperty(name = "app.features.sync.finance-notion.enabled", havingValue = "true")
class FinanceSyncScheduler {

    private final FinanceSyncService service;
    private final AtomicBoolean running = new AtomicBoolean();

    FinanceSyncScheduler(FinanceSyncService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${app.features.sync.finance-notion.poll-interval-ms}")
    public void poll() {
        if (running.compareAndSet(false, true)) {
            Thread.ofVirtual().name("finance-sync").start(() -> {
                try {
                    service.reconcile();
                } finally {
                    running.set(false);
                }
            });
        }
    }
}
