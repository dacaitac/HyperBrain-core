package com.hyperbrain.sync.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.hyperbrain.shared.messaging.ExternalSystem;
import com.hyperbrain.shared.messaging.SyncedEntityType;
import com.hyperbrain.shared.outbox.OutboxEvent;
import com.hyperbrain.support.TestFeatures;
import com.hyperbrain.sync.domain.model.AppleRouting;
import com.hyperbrain.sync.domain.model.CommandType;
import com.hyperbrain.sync.domain.model.CoreExecutable;
import com.hyperbrain.sync.domain.model.Operation;
import com.hyperbrain.sync.domain.model.PendingWriteCommand;
import com.hyperbrain.sync.domain.model.ReminderPayload;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.model.WriteCommand;
import com.hyperbrain.sync.domain.port.out.CoreExecutableRepository;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import com.hyperbrain.sync.domain.port.out.WriteCommandLogRepository;
import com.hyperbrain.sync.domain.port.out.WriteCommandPublisher;
import com.hyperbrain.sync.domain.model.CalendarEventPayload;
import com.hyperbrain.sync.infrastructure.WriteCommandWireMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("AppleEventPropagator")
class AppleEventPropagatorTest {

    private static final UUID USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID LOCAL_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final OffsetDateTime START = OffsetDateTime.of(2026, 7, 6, 9, 0, 0, 0, ZoneOffset.UTC);

    private static final String DELETE_ON_COMPLETION = "sync.apple-outbound.on-completion=delete";

    /** Everything the fixtures live in is in scope; the tests about the scope narrow it. */
    private static final AppleRouting ROUTING = new AppleRouting(
        List.of("Reminders", "HyperBrain", "Compras"),
        List.of("HyperBrain", "Trabajo", "DanielC"),
        "Reminders", "Compras", Map.of(
            "ACTIVITY", "HyperBrain", "LEARNING_SESSION", "HyperBrain",
            "TIME_BLOCK", "HyperBrain", "WORK", "Trabajo", "AGENDA", "DanielC"));

    private static final AppleRouting ONLY_REMINDERS = new AppleRouting(
        List.of("Reminders"), List.of(), ROUTING.defaultReminderList(), ROUTING.shoppingList(),
        ROUTING.calendarNames());

    private CoreExecutableRepository executableRepo;
    private SyncMappingRepository syncMappingRepo;
    private WriteCommandLogRepository commandLogRepo;
    private WriteCommandPublisher commandPublisher;
    private WriteCommandWireMapper wireMapper;
    private AppleEventPropagator service;

    @BeforeEach
    void setUp() {
        executableRepo = mock(CoreExecutableRepository.class);
        syncMappingRepo = mock(SyncMappingRepository.class);
        commandLogRepo = mock(WriteCommandLogRepository.class);
        commandPublisher = mock(WriteCommandPublisher.class);
        wireMapper =
            new WriteCommandWireMapper(new ObjectMapper().registerModule(new JavaTimeModule()));
        service = newService(ROUTING, "sync.apple-create-unlinked.enabled=true");
    }

    private AppleEventPropagator newService(AppleRouting routing, String... settings) {
        return new AppleEventPropagator(executableRepo, syncMappingRepo, commandLogRepo, commandPublisher,
            wireMapper, routing, TestFeatures.with(settings));
    }

    @Test
    @DisplayName("propagator contract: target is APPLE and only executables from known origins are eligible (CA-12)")
    void should_propagate_only_executables_from_known_origins() {
        // Then — the drain excludes origin == target before consulting shouldPropagate (CA-10)
        assertThat(service.target()).isEqualTo(ExternalSystem.APPLE);
        assertThat(service.shouldPropagate(ExternalSystem.NOTION, SyncedEntityType.EXECUTABLE)).isTrue();
        assertThat(service.shouldPropagate(ExternalSystem.SYSTEM, SyncedEntityType.EXECUTABLE)).isTrue();
        assertThat(service.shouldPropagate(ExternalSystem.UNKNOWN, SyncedEntityType.EXECUTABLE)).isFalse();
        assertThat(service.shouldPropagate(ExternalSystem.NOTION, SyncedEntityType.CYCLE)).isFalse();
        assertThat(service.shouldPropagate(ExternalSystem.SYSTEM, SyncedEntityType.OTHER)).isFalse();
    }

    @Test
    @DisplayName("events of other aggregates or unknown event types are ignored")
    void unrelated_events_are_ignored() {
        // When
        service.propagate(event("FINANCE_TRANSACTION", "FinanceTransactionLoggedEvent", "SYSTEM"));
        service.propagate(event("CORE_EXECUTABLE", "SomethingElseEvent", "SYSTEM"));

        // Then
        verifyNoInteractions(executableRepo, syncMappingRepo, commandLogRepo, commandPublisher);
    }

    @Test
    @DisplayName("CREATE: unmapped executable emits CREATED with null entity_id and logs pending row (CA-3)")
    void unmapped_executable_emits_created() {
        // Given
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("TODO")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID)).thenReturn(Optional.empty());
        when(commandLogRepo.findPendingCreateByLocalId(LOCAL_ID)).thenReturn(Optional.empty());

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableCreatedEvent", "SYSTEM"));

        // Then
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq(LOCAL_ID.toString()));
        WriteCommand command = captor.getValue();
        assertThat(command.operation()).isEqualTo(Operation.CREATED);
        assertThat(command.commandType()).isEqualTo(CommandType.REMINDER);
        assertThat(command.entityId()).isNull();

        ArgumentCaptor<PendingWriteCommand> pending = ArgumentCaptor.forClass(PendingWriteCommand.class);
        verify(commandLogRepo).upsertPending(pending.capture());
        assertThat(pending.getValue().commandId()).isEqualTo(command.commandId());
        assertThat(pending.getValue().localId()).isEqualTo(LOCAL_ID);
        assertThat(pending.getValue().userId()).isEqualTo(USER_ID);
        assertThat(pending.getValue().payloadJson()).contains("\"title\":\"Buy groceries\"");
    }

    @Test
    @DisplayName("UPDATE: mapped TODO executable emits UPDATED against the EventKit id (CA-2, CA-6)")
    void mapped_executable_emits_updated() {
        // Given
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("TODO")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.REMINDER));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.UPDATED);
        assertThat(captor.getValue().entityId()).isEqualTo("EK-1");
    }

    @Test
    @DisplayName("on-completion=delete, DONE mapped: emits DELETE so Apple removes the completed item")
    void done_task_with_mapping_emits_delete() {
        service = newService(ROUTING, DELETE_ON_COMPLETION);
        // Given — DONE with an existing Apple mapping: the reminder must be removed from Apple.
        // This covers ExecutableUpdatedEvent (Notion/SYSTEM origin) and TaskCompletedEvent alike.
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("DONE")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then a DELETE command targeting the existing EventKit id
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.DELETED);
        assertThat(captor.getValue().commandType()).isEqualTo(CommandType.REMINDER);
        assertThat(captor.getValue().entityId()).isEqualTo("EK-1");
        assertThat(captor.getValue().payload()).isNull();
    }

    @Test
    @DisplayName("DONE unmapped: no command is emitted (nothing to remove from Apple)")
    void done_task_without_mapping_is_skipped() {
        // Given — DONE but no Apple mapping: the reminder was never created or already deleted.
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("DONE")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.empty());

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM"));

        // Then
        verify(commandPublisher, never()).publish(any(), anyString());
        verifyNoInteractions(commandLogRepo);
    }

    @Test
    @DisplayName("ADR-039: a mapped TIME_BLOCK edited in Notion emits a CALENDAR_EVENT UPDATED (the block's EKEvent follows)")
    void mapped_time_block_emits_calendar_update() {
        // Given a live block already mirrored to Apple as a calendar event
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(executable("TIME_BLOCK", "PLANNED")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-block-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.CALENDAR_EVENT));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then a CALENDAR_EVENT UPDATE against the block's EventKit id, on the "HyperBrain" calendar
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-block-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.UPDATED);
        assertThat(captor.getValue().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(captor.getValue().entityId()).isEqualTo("EK-block-1");
        assertThat(((CalendarEventPayload) captor.getValue().payload()).calendarName())
            .isEqualTo("HyperBrain");
    }

    @Test
    @DisplayName("a change of calendar deletes the event and creates it again instead of updating it")
    void calendar_change_deletes_and_recreates() {
        // Given a block whose event was last written to another calendar
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(executable("TIME_BLOCK", "PLANNED")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-block-1")));
        when(commandLogRepo.findLastWrittenCalendarNameByLocalId(LOCAL_ID)).thenReturn(Optional.of("DanielC"));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher, times(2)).publish(captor.capture(), eq(LOCAL_ID.toString()));
        assertThat(captor.getAllValues()).extracting(WriteCommand::operation)
            .containsExactly(Operation.DELETED, Operation.CREATED);
        assertThat(captor.getAllValues().get(0).entityId()).isEqualTo("EK-block-1");
    }

    @Test
    @DisplayName("ADR-039: an unmapped TIME_BLOCK emits a CALENDAR_EVENT CREATE")
    void unmapped_time_block_emits_calendar_create() {
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(executable("TIME_BLOCK", "PLANNED")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID)).thenReturn(Optional.empty());
        when(commandLogRepo.findPendingCreateByLocalId(LOCAL_ID)).thenReturn(Optional.empty());

        service.propagate(event("CORE_EXECUTABLE", "ExecutableCreatedEvent", "SYSTEM"));

        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq(LOCAL_ID.toString()));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.CREATED);
        assertThat(captor.getValue().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(captor.getValue().entityId()).isNull();
    }

    @Test
    @DisplayName("ADR-039: a settled TIME_BLOCK (DONE) keeps its EKEvent — UPDATE, never DELETE")
    void settled_time_block_keeps_its_event() {
        // Given a settled block (DONE) still mapped to its calendar event
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(executable("TIME_BLOCK", "DONE")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-block-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.CALENDAR_EVENT));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM"));

        // Then the block's EKEvent is UPDATED (frozen window), never deleted on completion
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-block-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.UPDATED);
        assertThat(captor.getValue().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
    }

    @Test
    @DisplayName("an episode born DONE reaches the calendar: CREATE, not the delete-on-DONE path")
    void recorded_episode_is_created_on_the_calendar() {
        // Given the nap the system observed and recorded: born DONE and never mapped, since it is
        // announced by the very event that created it
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(recordedNap()));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID)).thenReturn(Optional.empty());
        when(commandLogRepo.findPendingCreateByLocalId(LOCAL_ID)).thenReturn(Optional.empty());

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableCreatedEvent", "SYSTEM"));

        // Then a CALENDAR_EVENT CREATE carrying the window it really happened in — the exemption a
        // settled TIME_BLOCK has (its event is a record of time) covers the episode too
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq(LOCAL_ID.toString()));
        WriteCommand command = captor.getValue();
        assertThat(command.operation()).isEqualTo(Operation.CREATED);
        assertThat(command.commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(command.entityId()).isNull();
        CalendarEventPayload payload = (CalendarEventPayload) command.payload();
        assertThat(payload.title()).isEqualTo("Siesta");
        assertThat(payload.startTime()).isEqualTo(START);
        assertThat(payload.endTime()).isEqualTo(START.plusHours(1));
        assertThat(payload.calendarName()).isEqualTo("HyperBrain");
    }

    @Test
    @DisplayName("re-timing a recorded episode UPDATES its event: the watch revising the nap must not delete it")
    void recorded_episode_is_updated_not_deleted_when_retimed() {
        // Given the same episode, now mapped: the watch revises its staging on every replan, so the
        // recorder re-times the row and announces it again — still DONE
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(recordedNap()));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-nap-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.CALENDAR_EVENT));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM"));

        // Then the event is moved, never removed — repairing only the CREATE would have left the
        // second replan of the day deleting the very event the first one placed
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-nap-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.UPDATED);
        assertThat(captor.getValue().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(captor.getValue().entityId()).isEqualTo("EK-nap-1");
    }

    @Test
    @DisplayName("on-completion=delete: an ordinary ACTIVITY the user completes has its event deleted")
    void user_completed_activity_still_deletes_its_event() {
        service = newService(ROUTING, DELETE_ON_COMPLETION);
        // Given an ACTIVITY that was planned and later marked done — no planner origin on it, which
        // is what separates it from an episode the system observed
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(executable("ACTIVITY", "DONE")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-activity-1")));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then only time records are exempt from the deletion
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-activity-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.DELETED);
        assertThat(captor.getValue().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(captor.getValue().entityId()).isEqualTo("EK-activity-1");
    }

    @Test
    @DisplayName("core#65: a mapped AGENDA edited (NOTION origin) write-backs a CALENDAR_EVENT on the 'DanielC' calendar")
    void mapped_agenda_writes_back_to_danielc() {
        // Given an AGENDA already synced from Google, edited (e.g. in Notion) — a non-Apple origin
        when(executableRepo.findById(LOCAL_ID))
            .thenReturn(Optional.of(executable("AGENDA", "TODO")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-agenda-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.CALENDAR_EVENT));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then a CALENDAR_EVENT UPDATE routed to "DanielC", never skipped as read-only
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-agenda-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.UPDATED);
        assertThat(captor.getValue().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(((CalendarEventPayload) captor.getValue().payload()).calendarName())
            .isEqualTo("DanielC");
    }

    @Test
    @DisplayName("on-completion=delete: TaskCompletedEvent on a mapped DONE row emits DELETE")
    void task_completed_event_emits_delete() {
        service = newService(ROUTING, DELETE_ON_COMPLETION);
        // Given — DONE via TaskCompletedEvent (e.g. HABIT marked done in Notion)
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("DONE")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));

        // When
        service.propagate(event("TASK", "TaskCompletedEvent", "SYSTEM"));

        // Then DELETE, not UPDATED with completed=true
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.DELETED);
    }

    @Test
    @DisplayName("type transition reminder->event: deletes the old reminder and creates a new event")
    void kind_transition_deletes_old_and_creates_new() {
        // Given an executable now typed ACTIVITY but previously written back as a REMINDER
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(executable("ACTIVITY", "TODO")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.REMINDER));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then a DELETE of the old reminder (grouped by its EventKit id) ...
        ArgumentCaptor<WriteCommand> deleteCaptor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(deleteCaptor.capture(), eq("EK-1"));
        assertThat(deleteCaptor.getValue().operation()).isEqualTo(Operation.DELETED);
        assertThat(deleteCaptor.getValue().commandType()).isEqualTo(CommandType.REMINDER);
        assertThat(deleteCaptor.getValue().entityId()).isEqualTo("EK-1");

        // ... and a CREATE of the new event (grouped by local id, null entity id)
        ArgumentCaptor<WriteCommand> createCaptor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(createCaptor.capture(), eq(LOCAL_ID.toString()));
        assertThat(createCaptor.getValue().operation()).isEqualTo(Operation.CREATED);
        assertThat(createCaptor.getValue().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(createCaptor.getValue().entityId()).isNull();

        // Distinct deterministic command ids, both logged pending
        assertThat(deleteCaptor.getValue().commandId()).isNotEqualTo(createCaptor.getValue().commandId());
        verify(commandLogRepo, times(2)).upsertPending(any());
    }

    @Test
    @DisplayName("same kind as last written: a normal UPDATE is emitted (no transition)")
    void same_kind_emits_plain_update() {
        // Given a TASK still mapped and last written as a REMINDER
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("TODO")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.REMINDER));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then a single UPDATE against the existing id, no delete
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.UPDATED);
        verify(commandLogRepo, times(1)).upsertPending(any());
    }

    @Test
    @DisplayName("BUYING re-lists on a same-kind UPDATE: the reminder is pinned to the 'Compras' list")
    void buying_update_targets_shopping_list() {
        // Given a BUYING executable already mapped and last written as a REMINDER (e.g. it used to
        // be a TASK): the kind is unchanged (REMINDER->REMINDER), so it is a plain UPDATE that must
        // move the reminder to the dedicated shopping list — even though its source_calendar is
        // "HyperBrain" (the helper default).
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(executable("BUYING", "TODO")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.REMINDER));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then a single UPDATE whose reminder payload targets the "Compras" list, not "HyperBrain"
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-1"));
        WriteCommand command = captor.getValue();
        assertThat(command.operation()).isEqualTo(Operation.UPDATED);
        assertThat(command.commandType()).isEqualTo(CommandType.REMINDER);
        assertThat(((ReminderPayload) command.payload()).listName()).isEqualTo("Compras");
        verify(commandLogRepo, times(1)).upsertPending(any());
    }

    @Test
    @DisplayName("DELETE of an unmapped executable is a no-op (propagateDelete only checks mapping presence)")
    void delete_of_unmapped_executable_is_a_no_op() {
        // Given — no Apple mapping for the deleted entity
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID)).thenReturn(Optional.empty());

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableDeletedEvent", "SYSTEM",
            "{\"type\":\"AGENDA\"}"));

        // Then
        verify(commandPublisher, never()).publish(any(), anyString());
        verifyNoInteractions(commandLogRepo);
    }

    @Test
    @DisplayName("system-generated executable is internal accounting and is never written back to Apple")
    void system_generated_executable_is_not_written_back() {
        // Given a focus-switch snapshot subtask (ADR-013 DR-06): the flag short-circuits before
        // the mapping is even consulted, so neither CREATE nor UPDATE is ever considered
        when(executableRepo.findById(LOCAL_ID))
            .thenReturn(Optional.of(executable("TASK", "DONE", true)));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableCreatedEvent", "SYSTEM"));
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM"));

        // Then no command is ever emitted or logged pending, and no mapping is looked up
        verify(commandPublisher, never()).publish(any(), anyString());
        verifyNoInteractions(commandLogRepo, syncMappingRepo);
    }

    @Test
    @DisplayName("CREATE already in flight for the executable: a different event does not emit a second CREATE")
    void pending_create_blocks_second_create() {
        // Given
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("TODO")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID)).thenReturn(Optional.empty());
        when(commandLogRepo.findPendingCreateByLocalId(LOCAL_ID)).thenReturn(Optional.of(
            new PendingWriteCommand(UUID.randomUUID(), USER_ID, LOCAL_ID,
                CommandType.REMINDER, Operation.CREATED, null, "{}", "PENDING")));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM"));

        // Then
        verify(commandPublisher, never()).publish(any(), anyString());
        verify(commandLogRepo, never()).upsertPending(any());
    }

    @Test
    @DisplayName("retry of the same outbox event reuses its deterministic command id and re-publishes")
    void retry_reuses_deterministic_command_id() {
        // Given the pending row left by the first (failed) attempt of this same outbox event
        OutboxEvent event = event("CORE_EXECUTABLE", "ExecutableCreatedEvent", "SYSTEM");
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("TODO")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID)).thenReturn(Optional.empty());

        service.propagate(event);
        ArgumentCaptor<WriteCommand> first = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(first.capture(), eq(LOCAL_ID.toString()));
        UUID commandId = first.getValue().commandId();
        when(commandLogRepo.findPendingCreateByLocalId(LOCAL_ID)).thenReturn(Optional.of(
            new PendingWriteCommand(commandId, USER_ID, LOCAL_ID,
                CommandType.REMINDER, Operation.CREATED, null, "{}", "PENDING")));

        // When the same event is drained again
        service.propagate(event);

        // Then the same command id is re-published (SQS + SentinelAPI dedup absorb it)
        ArgumentCaptor<WriteCommand> retried = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher, times(2)).publish(retried.capture(), eq(LOCAL_ID.toString()));
        assertThat(retried.getValue().commandId()).isEqualTo(commandId);
    }

    @Test
    @DisplayName("DELETE: mapped executable emits DELETED using the payload type hint (CA-4)")
    void delete_emits_deleted_command() {
        // Given
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableDeletedEvent", "SYSTEM",
            "{\"type\":\"ACTIVITY\"}"));

        // Then
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq("EK-1"));
        assertThat(captor.getValue().operation()).isEqualTo(Operation.DELETED);
        assertThat(captor.getValue().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(captor.getValue().entityId()).isEqualTo("EK-1");
        assertThat(captor.getValue().payload()).isNull();
        verifyNoInteractions(executableRepo);
    }

    @Test
    @DisplayName("DELETE without a sync_mapping needs no write-back")
    void delete_without_mapping_is_skipped() {
        // Given
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID)).thenReturn(Optional.empty());

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableDeletedEvent", "SYSTEM"));

        // Then
        verify(commandPublisher, never()).publish(any(), anyString());
        verifyNoInteractions(commandLogRepo);
    }

    @Test
    @DisplayName("missing executable row is skipped without publishing")
    void missing_executable_is_skipped() {
        // Given
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.empty());

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM"));

        // Then
        verify(commandPublisher, never()).publish(any(), anyString());
        verifyNoInteractions(commandLogRepo);
    }

    @ParameterizedTest(name = "{0} emits {1} with completed={2}")
    @CsvSource({"DONE, UPDATED, true", "FAILED, UPDATED, true", "TODO, UPDATED, false"})
    @DisplayName("by default completing a mapped row checks its reminder off and keeps it")
    void completing_marks_the_reminder_completed(String status, Operation operation, boolean completed) {
        // Given
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task(status)));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then
        WriteCommand command = publishedTo("EK-1");
        assertThat(command.operation()).isEqualTo(operation);
        assertThat(command.entityId()).isEqualTo("EK-1");
        assertThat(((ReminderPayload) command.payload()).completed()).isEqualTo(completed);
    }

    @Test
    @DisplayName("by default completing a mapped calendar row keeps its event")
    void completing_keeps_the_calendar_event() {
        // Given
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(executable("ACTIVITY", "DONE")));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then
        assertThat(publishedTo("EK-1").operation()).isEqualTo(Operation.UPDATED);
    }

    @ParameterizedTest(name = "apple-create-unlinked={0}, {1}: created={2}")
    @CsvSource({
        "true,  ExecutableUpdatedEvent, true",
        "false, ExecutableUpdatedEvent, false",
        "true,  ExecutableCreatedEvent, true",
        "false, ExecutableCreatedEvent, true"})
    @DisplayName("an update of a row never linked to Apple creates it only with apple-create-unlinked on")
    void unlinked_rows_are_created_only_when_allowed(boolean enabled, String eventType, boolean created) {
        // Given
        service = newService(ROUTING, "sync.apple-create-unlinked.enabled=" + enabled);
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(task("TODO")));

        // When
        service.propagate(event("CORE_EXECUTABLE", eventType, "SYSTEM"));

        // Then
        verify(commandPublisher, times(created ? 1 : 0)).publish(any(), eq(LOCAL_ID.toString()));
    }

    @ParameterizedTest(name = "{0} read from \"{1}\" is written: {2}")
    @CsvSource({
        "TASK,       Reminders,  true",
        "TASK,       '',         true",
        "TASK,       Compras,    false",
        "TASK,       HyperBrain, false",
        "BUYING,     Reminders,  false",
        "ACTIVITY,   HyperBrain, false",
        "AGENDA,     DanielC,    false",
        "TIME_BLOCK, '',         false"})
    @DisplayName("only the lists and calendars in scope are written to")
    void only_the_scope_is_written_to(String type, String sourceCalendar, boolean written) {
        // Given
        service = newService(ONLY_REMINDERS);
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(
            new CoreExecutable(LOCAL_ID, USER_ID, "Buy groceries", null, type, "TODO", START, null,
                sourceCalendar, false, null)));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableCreatedEvent", "NOTION"));

        // Then
        if (written) {
            assertThat(((ReminderPayload) publishedTo(LOCAL_ID.toString()).payload()).listName())
                .isEqualTo("Reminders");
        } else {
            verifyNoInteractions(commandPublisher, commandLogRepo);
        }
    }

    @ParameterizedTest(name = "{0} is deleted: {1}")
    @CsvSource(delimiter = '|', value = {
        "{\"type\":\"TASK\"}|true",
        "{\"type\":\"TASK\",\"source_calendar\":\"Reminders\"}|true",
        "{\"type\":\"TASK\",\"source_calendar\":\"Compras\"}|false",
        "{\"type\":\"BUYING\"}|false",
        "{\"type\":\"ACTIVITY\"}|false",
        "{}|true"})
    @DisplayName("a deleted row removes its Apple item unless it is known to be out of scope")
    void deletes_stay_inside_the_scope(String payload, boolean deleted) {
        // Given
        service = newService(ONLY_REMINDERS);
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableDeletedEvent", "NOTION", payload));

        // Then
        verify(commandPublisher, times(deleted ? 1 : 0)).publish(any(), eq("EK-1"));
    }

    @Test
    @DisplayName("a row that stops being a calendar event is left alone while calendars are out of scope")
    void kind_transition_from_an_out_of_scope_kind_does_nothing() {
        // Given
        service = newService(ONLY_REMINDERS);
        when(executableRepo.findById(LOCAL_ID)).thenReturn(Optional.of(
            new CoreExecutable(LOCAL_ID, USER_ID, "Buy groceries", null, "TASK", "TODO", START, null,
                null, false, null)));
        when(syncMappingRepo.findByExternalSystemAndLocalId("APPLE", LOCAL_ID))
            .thenReturn(Optional.of(mapping("EK-1")));
        when(commandLogRepo.findLastWrittenCommandTypeByLocalId(LOCAL_ID))
            .thenReturn(Optional.of(CommandType.CALENDAR_EVENT));

        // When
        service.propagate(event("CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION"));

        // Then
        verifyNoInteractions(commandPublisher);
    }

    private WriteCommand publishedTo(String groupKey) {
        ArgumentCaptor<WriteCommand> captor = ArgumentCaptor.forClass(WriteCommand.class);
        verify(commandPublisher).publish(captor.capture(), eq(groupKey));
        return captor.getValue();
    }

    private static OutboxEvent event(String aggregateType, String eventType, String sourceSystem) {
        return event(aggregateType, eventType, sourceSystem, "{}");
    }

    private static OutboxEvent event(String aggregateType, String eventType, String sourceSystem, String payload) {
        return new OutboxEvent(
            UUID.fromString("33333333-3333-3333-3333-333333333333"),
            aggregateType, LOCAL_ID.toString(), eventType, payload, sourceSystem, OffsetDateTime.now());
    }

    private static CoreExecutable task(String status) {
        return executable("TASK", status);
    }

    private static CoreExecutable executable(String type, String status) {
        return executable(type, status, false);
    }

    private static CoreExecutable executable(String type, String status, boolean systemGenerated) {
        return new CoreExecutable(LOCAL_ID, USER_ID, "Buy groceries", null, type, status, START, null,
            "HyperBrain", systemGenerated, null);
    }

    /**
     * The nap the recorder writes: an {@code ACTIVITY} born {@code DONE} over the window it really
     * happened in, authored by the planner and explicitly not internal accounting.
     */
    private static CoreExecutable recordedNap() {
        return new CoreExecutable(LOCAL_ID, USER_ID, "Siesta", null, "ACTIVITY", "DONE",
            START, START.plusHours(1), null, false, "PLANNER");
    }

    private static SyncMapping mapping(String externalId) {
        return new SyncMapping(UUID.randomUUID(), USER_ID, LOCAL_ID,
            "APPLE", externalId, "checksum", "SYNCED", OffsetDateTime.now());
    }
}
