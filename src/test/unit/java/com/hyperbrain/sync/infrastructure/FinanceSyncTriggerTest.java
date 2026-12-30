package com.hyperbrain.sync.infrastructure;

import com.hyperbrain.shared.features.FeaturesProperties;
import com.hyperbrain.sync.application.FinanceSyncService;
import com.hyperbrain.sync.domain.model.FinanceEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;

class FinanceSyncTriggerTest {

    private final FinanceSyncService service = mock(FinanceSyncService.class);
    private FinanceSyncTrigger trigger;

    private FinanceSyncTrigger trigger(long debounceMs) {
        FeaturesProperties features = mock(FeaturesProperties.class, RETURNS_DEEP_STUBS);
        when(features.sync().financeNotion()).thenReturn(
            new FeaturesProperties.FinanceNotion(true, debounceMs, 10, LocalDate.of(2026, 1, 1), 25));
        return new FinanceSyncTrigger(service, features);
    }

    @AfterEach
    void stop() {
        trigger.stop();
    }

    @Test
    @DisplayName("a burst of changes shares one pass, and nothing runs on its own afterwards")
    void coalesces_and_does_not_repeat() throws InterruptedException {
        trigger = trigger(100);

        trigger.request();
        trigger.request();
        trigger.request();

        // Sleeps before verifying: reconcile is synchronized, so a waiting verification would hold it.
        Thread.sleep(600);
        verify(service, times(1)).reconcile();
    }

    @Test
    @DisplayName("a pass that fails is repeated a limited number of times")
    void retries_a_failed_pass() throws InterruptedException {
        FinanceSyncService.Summary summary = new FinanceSyncService.Summary();
        summary.failed = 1;
        when(service.reconcile()).thenReturn(Map.of(FinanceEntity.TRANSACTION, summary));
        trigger = trigger(10);

        trigger.request();

        Thread.sleep(1500);
        verify(service, times(FinanceSyncTrigger.MAX_RETRIES + 1)).reconcile();
    }
}
