package com.hyperbrain.sync.infrastructure;

import com.hyperbrain.shared.features.FeaturesProperties;
import com.hyperbrain.sync.application.FinanceSyncService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the finance reconciliation when there is a reason to: a Notion webhook about a finance page,
 * and the start of the application, which recovers what happened while it was down. There is no
 * periodic pass. Requests that arrive together share one pass; a pass that could not finish is
 * retried a few times, since nothing else would come back for it.
 */
@Component
@ConditionalOnProperty(name = "app.features.sync.finance-notion.enabled", havingValue = "true")
class FinanceSyncTrigger {

    static final int MAX_RETRIES = 5;

    private static final Logger log = LoggerFactory.getLogger(FinanceSyncTrigger.class);

    private final FinanceSyncService service;
    private final long debounceMs;
    private final long retryMs;
    private final AtomicBoolean pending = new AtomicBoolean();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("finance-sync").daemon().factory());
    private int retries;

    FinanceSyncTrigger(FinanceSyncService service, FeaturesProperties features) {
        this.service = service;
        this.debounceMs = features.sync().financeNotion().debounceMs();
        this.retryMs = features.sync().financeNotion().retryMs();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        request();
    }

    /** Asks for a pass. A change that arrives while one is running gets the next one. */
    public void request() {
        if (pending.compareAndSet(false, true)) {
            executor.schedule(this::run, debounceMs, TimeUnit.MILLISECONDS);
        }
    }

    private void run() {
        pending.set(false);
        boolean failed;
        try {
            failed = service.reconcile().values().stream().anyMatch(summary -> summary.failed > 0);
        } catch (RuntimeException ex) {
            log.error("Finance sync pass failed", ex);
            failed = true;
        }
        if (!failed) {
            retries = 0;
        } else if (retries < MAX_RETRIES) {
            retries++;
            executor.schedule(this::request, retryMs * retries, TimeUnit.MILLISECONDS);
        } else {
            retries = 0;
            log.error("Finance sync still failing after {} retries; waiting for the next change", MAX_RETRIES);
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }
}
