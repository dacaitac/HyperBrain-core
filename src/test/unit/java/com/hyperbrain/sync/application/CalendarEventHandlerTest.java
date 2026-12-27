package com.hyperbrain.sync.application;

import com.hyperbrain.core.application.rule.EndTimeInvariantRule;
import com.hyperbrain.prioritizer.application.OnIngestionPriorityReflector;
import com.hyperbrain.shared.outbox.OutboxEvent;
import com.hyperbrain.shared.outbox.OutboxRepository;
import com.hyperbrain.support.TestFeatures;
import com.hyperbrain.sync.domain.model.AppleRouting;
import com.hyperbrain.sync.domain.model.CoreExecutable;
import com.hyperbrain.sync.domain.model.EntityType;
import com.hyperbrain.sync.domain.model.ExecutableSnapshot;
import com.hyperbrain.sync.domain.model.Operation;
import com.hyperbrain.sync.domain.model.SentinelEvent;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.CoreExecutableRepository;
import com.hyperbrain.core.domain.model.ReleaseCause;
import com.hyperbrain.core.domain.port.in.ExecutableContainmentService;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import com.hyperbrain.sync.domain.port.out.SyncSnapshotRepository;
import com.hyperbrain.sync.domain.port.out.WriteCommandLogRepository;
import com.hyperbrain.sync.infrastructure.PayloadParser;
import com.hyperbrain.sync.support.ExecutableSnapshotBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@DisplayName("CalendarEventHandler")
class CalendarEventHandlerTest {

    private CoreExecutableRepository executableRepo;
    private SyncSnapshotRepository snapshotRepo;
    private SyncMappingRepository syncMappingRepo;
    private OutboxRepository outboxRepo;
    private OnIngestionPriorityReflector priorityReflector;
    private ExecutableContainmentService containment;
    private WriteCommandLogRepository commandLogRepo;
    private CalendarEventHandler handler;

    private static final AppleRouting ROUTING = new AppleRouting(
        List.of(), List.of("Work", "Personal", "DanielC"), "", "", Map.of());

    private static final UUID USER_ID =
        UUID.fromString("00000000-0000-0000-0000-000000000001");

    @BeforeEach
    void setUp() {
        executableRepo = mock(CoreExecutableRepository.class);
        snapshotRepo = mock(SyncSnapshotRepository.class);
        syncMappingRepo = mock(SyncMappingRepository.class);
        outboxRepo = mock(OutboxRepository.class);
        priorityReflector = mock(OnIngestionPriorityReflector.class);
        containment = mock(ExecutableContainmentService.class);
        commandLogRepo = mock(WriteCommandLogRepository.class);
        // No write of ours matches, unless a test says otherwise: an inbound event is a new one.
        when(commandLogRepo.findCalendarWriteByContent(any(), any(), any(), any()))
            .thenReturn(Optional.empty());
        handler = newHandler(ROUTING);
    }

    private CalendarEventHandler newHandler(AppleRouting routing) {
        PayloadParser parser = new PayloadParser(new ObjectMapper().registerModule(new JavaTimeModule()));
        return new CalendarEventHandler(executableRepo, snapshotRepo, syncMappingRepo,
            outboxRepo, new EndTimeInvariantRule(TestFeatures.ALL_ON)::apply, priorityReflector, parser, routing,
            containment, commandLogRepo, USER_ID, TestFeatures.shipped());
    }

    @Test
    @DisplayName("CREATED: persists executable with type=ACTIVITY and correct calendar name")
    void created_maps_to_activity() {
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-1"))
            .thenReturn(Optional.empty());
        ArgumentCaptor<ExecutableSnapshot> captor = ArgumentCaptor.forClass(ExecutableSnapshot.class);

        handler.handle(calendarEvent("EKEvent-1", Operation.CREATED, calendarPayload("Work")));

        verify(executableRepo).upsert(captor.capture());
        assertThat(captor.getValue().type()).isEqualTo("ACTIVITY");
        assertThat(captor.getValue().name()).isEqualTo("Team meeting");
        assertThat(captor.getValue().sourceCalendar()).isEqualTo("Work");
        verify(outboxRepo).append(any(OutboxEvent.class));
    }

    @Test
    @DisplayName("CREATED: start_time and end_time are mapped correctly")
    void created_maps_times() {
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-2"))
            .thenReturn(Optional.empty());
        ArgumentCaptor<ExecutableSnapshot> captor = ArgumentCaptor.forClass(ExecutableSnapshot.class);

        handler.handle(calendarEvent("EKEvent-2", Operation.CREATED, calendarPayload("Personal")));

        verify(executableRepo).upsert(captor.capture());
        assertThat(captor.getValue().startTime()).isNotNull();
        assertThat(captor.getValue().endTime()).isNotNull();
    }

    @Test
    @DisplayName("UPDATED with same checksum: discards silently")
    void updated_same_checksum_discards() {
        String payload = calendarPayload("Work");
        String checksum = ChecksumCalculator.compute("EKEvent-3", "UPDATED", payload);
        SyncMapping existing = syncMapping("EKEvent-3", UUID.randomUUID(), checksum);
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-3"))
            .thenReturn(Optional.of(existing));

        handler.handle(calendarEvent("EKEvent-3", Operation.UPDATED, payload));

        verifyNoInteractions(executableRepo, snapshotRepo, outboxRepo);
    }

    @Test
    @DisplayName("UPDATED with different checksum: merges onto the current row — status and type are kept (ADR-012 D1)")
    void updated_different_checksum_merges() {
        UUID localId = UUID.randomUUID();
        SyncMapping existing = syncMapping("EKEvent-4", localId, "stale");
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-4"))
            .thenReturn(Optional.of(existing));
        // Current row is an AGENDA entity in progress: Apple must not reset either field.
        when(snapshotRepo.findExecutable(localId)).thenReturn(Optional.of(
            ExecutableSnapshotBuilder.snapshot().id(localId).userId(USER_ID)
                .type("AGENDA").status("IN_PROGRESS").build()));
        ArgumentCaptor<ExecutableSnapshot> captor = ArgumentCaptor.forClass(ExecutableSnapshot.class);

        handler.handle(calendarEvent("EKEvent-4", Operation.UPDATED, calendarPayload("Personal")));

        verify(executableRepo).upsert(captor.capture());
        assertThat(captor.getValue().sourceCalendar()).isEqualTo("Personal");
        assertThat(captor.getValue().id()).isEqualTo(localId);
        assertThat(captor.getValue().type()).isEqualTo("AGENDA");
        assertThat(captor.getValue().status()).isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("DELETED of an executable-backed event: removes records and appends outbox event")
    void deleted_removes_and_appends_outbox() {
        UUID localId = UUID.randomUUID();
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-5"))
            .thenReturn(Optional.of(syncMapping("EKEvent-5", localId, "x")));
        when(executableRepo.findById(localId)).thenReturn(Optional.of(executable(localId)));

        handler.handle(calendarEvent("EKEvent-5", Operation.DELETED, null));

        verify(executableRepo).deleteById(localId);
        verify(syncMappingRepo).deleteByExternalSystemAndId("APPLE", "EKEvent-5");
        verify(outboxRepo).append(any(OutboxEvent.class));
    }

    @Test
    @DisplayName("DELETED lets whatever the row held go — with its hour — BEFORE deleting it (ADR-040 D10)")
    void deleted_releases_members_before_deleting() {
        UUID blockId = UUID.randomUUID();
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-D10"))
            .thenReturn(Optional.of(syncMapping("EKEvent-D10", blockId, "x")));
        when(executableRepo.findById(blockId)).thenReturn(Optional.of(executable(blockId)));

        handler.handle(calendarEvent("EKEvent-D10", Operation.DELETED, null));

        // Letting the database detach members on cascade would mutate rows with no domain pass and no
        // event, leaving the mirrors holding the hour of a block that no longer exists.
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(containment, executableRepo);
        order.verify(containment).releaseMembers(
            org.mockito.ArgumentMatchers.eq(blockId),
            org.mockito.ArgumentMatchers.eq(ReleaseCause.USER_DETACH),
            any());
        order.verify(executableRepo).deleteById(blockId);
    }

    @Test
    @DisplayName("DELETED with no mapping: no-op")
    void deleted_without_mapping_is_noop() {
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-9"))
            .thenReturn(Optional.empty());

        handler.handle(calendarEvent("EKEvent-9", Operation.DELETED, null));

        verifyNoInteractions(executableRepo, containment, outboxRepo);
        verify(syncMappingRepo, never()).deleteByExternalSystemAndId(any(), any());
    }

    @Test
    @DisplayName("outbox event carries source_system=APPLE for loop protection")
    void outbox_event_source_system_is_apple() {
        when(syncMappingRepo.findByExternalSystemAndId(eq("APPLE"), any()))
            .thenReturn(Optional.empty());
        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);

        handler.handle(calendarEvent("EKEvent-6", Operation.CREATED, calendarPayload("Work")));

        verify(outboxRepo).append(captor.capture());
        assertThat(captor.getValue().sourceSystem()).isEqualTo("APPLE");
    }

    @Test
    @DisplayName("echo of our own write under a reassigned id updates OUR row — never a second one")
    void echo_under_reassigned_id_is_adopted() {
        // The production failure: an executable that becomes AGENDA mid-ingestion re-homes its event
        // from the iCloud calendar to the Google one; EventKit cannot move an event across accounts, so
        // it recreates it with a new identifier and our own write comes back as an unknown CREATED.
        UUID agenda = UUID.randomUUID();
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-reborn"))
            .thenReturn(Optional.empty());
        // The parser normalises the payload's offset, so the window is matched by instant.
        when(commandLogRepo.findCalendarWriteByContent(
            eq("Team meeting"),
            argThat(start -> start.isEqual(OffsetDateTime.parse("2026-07-07T09:00:00-05:00"))),
            argThat(end -> end.isEqual(OffsetDateTime.parse("2026-07-07T10:00:00-05:00"))),
            any())).thenReturn(Optional.of(agenda));
        when(snapshotRepo.findExecutable(agenda)).thenReturn(Optional.of(
            ExecutableSnapshotBuilder.snapshot().id(agenda).userId(USER_ID)
                .type("AGENDA").status("TODO").build()));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", agenda))
            .thenReturn(Optional.of(syncMapping("EKEvent-dead", agenda, "x")));
        ArgumentCaptor<ExecutableSnapshot> captor = ArgumentCaptor.forClass(ExecutableSnapshot.class);

        handler.handle(calendarEvent("EKEvent-reborn", Operation.CREATED, calendarPayload("DanielC")));

        // The agenda entry keeps its identity AND its type: no duplicate, and no demotion to ACTIVITY.
        verify(executableRepo).upsert(captor.capture());
        assertThat(captor.getValue().id()).isEqualTo(agenda);
        assertThat(captor.getValue().type()).isEqualTo("AGENDA");
        // And the mapping now points at the live identifier: the dead one is dropped first, so the
        // executable is never left holding two.
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(syncMappingRepo);
        order.verify(syncMappingRepo).deleteByExternalSystemAndId("APPLE", "EKEvent-dead");
        order.verify(syncMappingRepo).insert(argThat(m ->
            m.externalId().equals("EKEvent-reborn") && m.localId().equals(agenda)));
    }

    @Test
    @DisplayName("an event nobody wrote is still a new ACTIVITY — adoption never invents an owner")
    void unrelated_event_is_created_as_new() {
        when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-foreign"))
            .thenReturn(Optional.empty());
        ArgumentCaptor<ExecutableSnapshot> captor = ArgumentCaptor.forClass(ExecutableSnapshot.class);

        handler.handle(calendarEvent("EKEvent-foreign", Operation.CREATED, calendarPayload("Work")));

        verify(executableRepo).upsert(captor.capture());
        assertThat(captor.getValue().type()).isEqualTo("ACTIVITY");
        verify(syncMappingRepo, never()).deleteByExternalSystemAndId(any(), any());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Operation.class)
    @DisplayName("with no calendar in scope, no calendar event changes anything")
    void nothing_comes_in_without_calendars(Operation operation) {
        // Given
        handler = newHandler(new AppleRouting(List.of("Reminders"), List.of(), "Reminders", "Compras", Map.of()));
        UUID localId = UUID.randomUUID();
        if (operation == Operation.DELETED) {
            when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-9"))
                .thenReturn(Optional.of(syncMapping("EKEvent-9", localId, "any")));
            when(executableRepo.findById(localId)).thenReturn(Optional.of(executable(localId)));
        }

        // When
        handler.handle(calendarEvent("EKEvent-9", operation,
            operation == Operation.DELETED ? null : calendarPayload("Work")));

        // Then
        verify(executableRepo, never()).deleteById(any());
        verify(executableRepo, never()).upsert(any());
        verifyNoInteractions(outboxRepo, containment, priorityReflector);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Operation.class)
    @DisplayName("a calendar the core only writes to brings nothing in, not even a deletion")
    void nothing_comes_in_from_write_only_calendars(Operation operation) {
        // Given
        handler = newHandler(new AppleRouting(
            List.of("Reminders"), List.of(), "Reminders", "Compras", Map.of(), List.of("Work")));
        UUID localId = UUID.randomUUID();
        if (operation == Operation.DELETED) {
            when(syncMappingRepo.findByExternalSystemAndId("APPLE", "EKEvent-9"))
                .thenReturn(Optional.of(syncMapping("EKEvent-9", localId, "any")));
            when(executableRepo.findById(localId)).thenReturn(Optional.of(executable(localId)));
        }

        // When
        handler.handle(calendarEvent("EKEvent-9", operation,
            operation == Operation.DELETED ? null : calendarPayload("Work")));

        // Then
        verify(executableRepo, never()).deleteById(any());
        verify(executableRepo, never()).upsert(any());
        verifyNoInteractions(outboxRepo, containment, priorityReflector);
    }

    @Test
    @DisplayName("a change to an event that was never linked creates nothing")
    void update_of_unlinked_event_is_ignored() {
        handler.handle(calendarEvent("EKEvent-old", Operation.UPDATED, calendarPayload("Work")));

        verify(executableRepo, never()).upsert(any());
        verify(syncMappingRepo, never()).insert(any());
        verifyNoInteractions(outboxRepo);
    }

    private static SentinelEvent calendarEvent(String entityId, Operation op, String payload) {
        return new SentinelEvent(
            "1", UUID.randomUUID().toString(), "APPLE",
            EntityType.CALENDAR_EVENT, entityId, op,
            OffsetDateTime.parse("2026-07-06T10:00:00-05:00"), payload);
    }

    private static String calendarPayload(String calendarName) {
        return """
            {
              "title": "Team meeting",
              "start_time": "2026-07-07T09:00:00-05:00",
              "end_time": "2026-07-07T10:00:00-05:00",
              "all_day": false,
              "notes": null,
              "calendar_id": "EKCalendar-work",
              "calendar_name": "%s",
              "location": null,
              "alarms": []
            }
            """.formatted(calendarName);
    }

    private static SyncMapping syncMapping(String externalId, UUID localId, String checksum) {
        return syncMapping(externalId, localId, checksum, OffsetDateTime.now());
    }

    private static SyncMapping syncMapping(String externalId, UUID localId, String checksum,
                                           OffsetDateTime lastSyncedAt) {
        return new SyncMapping(
            UUID.randomUUID(), USER_ID, localId,
            "APPLE", externalId, checksum, "SYNCED", lastSyncedAt);
    }

    private static CoreExecutable executable(UUID id) {
        return new CoreExecutable(
            id, USER_ID, "Team meeting", null, "ACTIVITY", "TODO", null, null, "Work", false, null);
    }
}
