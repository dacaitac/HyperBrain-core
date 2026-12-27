package com.hyperbrain.sync.application;

import com.hyperbrain.sync.domain.model.AppleEventRef;
import com.hyperbrain.sync.domain.model.AppleReminderRef;
import com.hyperbrain.sync.domain.model.AppleRouting;
import com.hyperbrain.sync.domain.model.CoreExecutable;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import com.hyperbrain.sync.domain.port.out.UnlinkedExecutableRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AppleLinkService")
class AppleLinkServiceTest {

    private static final UUID USER = UUID.randomUUID();
    private static final OffsetDateTime DUE = OffsetDateTime.parse("2026-12-10T09:00:00-05:00");

    @Mock private UnlinkedExecutableRepository executableRepo;
    @Mock private SyncMappingRepository syncMappingRepo;

    private AppleLinkService service;

    @BeforeEach
    void setUp() {
        AppleRouting routing =
            new AppleRouting(List.of("Reminders"), List.of(), "Reminders", "Compras", Map.of());
        service = new AppleLinkService(executableRepo, syncMappingRepo, routing, USER);
    }

    @Test
    @DisplayName("links the only row with the reminder's title, without checksum")
    void links_by_title() {
        CoreExecutable row = row("Water the plants", DUE);
        when(executableRepo.findWithoutMapping("APPLE")).thenReturn(List.of(row));

        AppleLinkService.Report report =
            service.link(List.of(reminder("a", " water the plants", "Reminders")), true);

        ArgumentCaptor<SyncMapping> mapping = ArgumentCaptor.forClass(SyncMapping.class);
        verify(syncMappingRepo).insert(mapping.capture());
        assertThat(mapping.getValue().localId()).isEqualTo(row.id());
        assertThat(mapping.getValue().lastKnownChecksum()).isNull();
        assertThat(report.linked()).hasSize(1);
    }

    @Test
    @DisplayName("without apply only proposes")
    void dry_run_writes_nothing() {
        when(executableRepo.findWithoutMapping("APPLE")).thenReturn(List.of(row("Call", DUE)));

        AppleLinkService.Report report = service.link(List.of(reminder("a", "Call", "Reminders")), false);

        assertThat(report.linked()).hasSize(1);
        verify(syncMappingRepo, never()).insert(any());
    }

    @Test
    @DisplayName("two reminders claiming one row are ambiguous and neither is linked")
    void rival_reminders_are_ambiguous() {
        when(executableRepo.findWithoutMapping("APPLE")).thenReturn(List.of(row("Call", DUE)));

        AppleLinkService.Report report = service.link(
            List.of(reminder("a", "Call", "Reminders"), reminder("b", "Call", "Reminders")), true);

        assertThat(report.ambiguous()).hasSize(2);
        verify(syncMappingRepo, never()).insert(any());
    }

    @Test
    @DisplayName("reports what has no row and ignores other lists")
    void reports_unmatched_and_out_of_scope() {
        when(executableRepo.findWithoutMapping("APPLE")).thenReturn(List.of());

        AppleLinkService.Report report = service.link(
            List.of(reminder("a", "Call", "Reminders"), reminder("b", "Milk", "Compras")), true);

        assertThat(report.unmatched()).containsExactly("Call");
        assertThat(report.outOfScope()).isEqualTo(1);
    }

    @Test
    @DisplayName("links an event with the same title, start and destination calendar")
    void links_events() {
        CoreExecutable row = activity("Vet");
        when(executableRepo.findWithoutMapping("APPLE")).thenReturn(List.of(row));

        AppleLinkService.EventReport report =
            eventService().linkEvents(List.of(event("e", "vet", "HyperBrain", false)), true);

        ArgumentCaptor<SyncMapping> mapping = ArgumentCaptor.forClass(SyncMapping.class);
        verify(syncMappingRepo).insert(mapping.capture());
        assertThat(mapping.getValue().localId()).isEqualTo(row.id());
        assertThat(report.linked()).hasSize(1);
        assertThat(report.missing()).isEmpty();
    }

    @Test
    @DisplayName("a series, another calendar or two candidates are doubtful and left alone")
    void doubtful_events_are_not_linked() {
        when(executableRepo.findWithoutMapping("APPLE"))
            .thenReturn(List.of(activity("Series"), activity("Elsewhere"), activity("Twice"), activity("New")));

        AppleLinkService.EventReport report = eventService().linkEvents(List.of(
            event("a", "Series", "HyperBrain", true),
            event("b", "Elsewhere", "Casa", false),
            event("c", "Twice", "HyperBrain", false),
            event("d", "Twice", "HyperBrain", false)), true);

        assertThat(report.doubtful()).extracting(AppleLinkService.Row::title)
            .containsExactly("Series", "Elsewhere", "Twice");
        assertThat(report.missing()).extracting(AppleLinkService.Row::title).containsExactly("New");
        verify(syncMappingRepo, never()).insert(any());
    }

    private AppleLinkService eventService() {
        AppleRouting routing = new AppleRouting(List.of("Reminders"), List.of(), "Reminders", "Compras",
            Map.of("ACTIVITY", "HyperBrain"), List.of("HyperBrain"));
        return new AppleLinkService(executableRepo, syncMappingRepo, routing, USER);
    }

    private static AppleEventRef event(String id, String title, String calendar, boolean recurring) {
        return new AppleEventRef(id, title, calendar, DUE, recurring);
    }

    private static CoreExecutable activity(String name) {
        return new CoreExecutable(
            UUID.randomUUID(), USER, name, null, "ACTIVITY", "TODO", DUE, null, null, false, "SYNC");
    }

    private static AppleReminderRef reminder(String id, String title, String list) {
        return new AppleReminderRef(id, title, list, DUE);
    }

    private static CoreExecutable row(String name, OffsetDateTime due) {
        return new CoreExecutable(
            UUID.randomUUID(), USER, name, null, "TASK", "TODO", due, null, null, false, "SYNC");
    }
}
