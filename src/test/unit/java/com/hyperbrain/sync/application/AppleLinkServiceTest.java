package com.hyperbrain.sync.application;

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

    private static AppleReminderRef reminder(String id, String title, String list) {
        return new AppleReminderRef(id, title, list, DUE);
    }

    private static CoreExecutable row(String name, OffsetDateTime due) {
        return new CoreExecutable(
            UUID.randomUUID(), USER, name, null, "TASK", "TODO", due, null, null, false, "SYNC");
    }
}
