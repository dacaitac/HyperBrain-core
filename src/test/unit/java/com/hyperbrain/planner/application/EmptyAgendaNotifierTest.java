package com.hyperbrain.planner.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.support.TestFeatures;
import com.hyperbrain.sync.domain.port.out.WriteCommandLogRepository;
import com.hyperbrain.sync.domain.port.out.WriteCommandPublisher;
import com.hyperbrain.sync.infrastructure.WriteCommandWireMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DisplayName("EmptyAgendaNotifier: the notice of an empty day")
class EmptyAgendaNotifierTest {

    @ParameterizedTest(name = "empty-agenda-notice={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("the reminder is sent only while the notice is on")
    void sent_only_while_enabled(boolean enabled) {
        WriteCommandPublisher publisher = mock(WriteCommandPublisher.class);
        WriteCommandLogRepository log = mock(WriteCommandLogRepository.class);
        EmptyAgendaNotifier notifier = new EmptyAgendaNotifier(publisher, log,
            new WriteCommandWireMapper(new ObjectMapper().findAndRegisterModules()),
            TestFeatures.with("planner.empty-agenda-notice.enabled=" + enabled));

        notifier.proposeNextDay(UUID.randomUUID(), LocalDate.of(2026, 12, 1), "",
            OffsetDateTime.parse("2026-12-01T10:00:00Z"));

        verify(publisher, times(enabled ? 1 : 0)).publish(any(), any());
        verify(log, times(enabled ? 1 : 0)).upsertPending(any());
    }
}
