package com.hyperbrain.sync.domain.service;

import com.hyperbrain.sync.domain.model.AppleRouting;
import com.hyperbrain.sync.domain.model.CalendarEventPayload;
import com.hyperbrain.sync.domain.model.CommandType;
import com.hyperbrain.sync.domain.model.CoreExecutable;
import com.hyperbrain.sync.domain.model.Operation;
import com.hyperbrain.sync.domain.model.ReminderPayload;
import com.hyperbrain.sync.domain.model.WriteCommand;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("WriteCommandFactory")
class WriteCommandFactoryTest {

    private static final AppleRouting ROUTING = routingTo(Map.of());

    private static final UUID COMMAND_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final OffsetDateTime START = OffsetDateTime.of(2026, 7, 6, 9, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime END = OffsetDateTime.of(2026, 7, 6, 10, 0, 0, 0, ZoneOffset.UTC);

    @Test
    @DisplayName("TASK maps to a REMINDER whose due date is the start_time (not end_time)")
    void task_maps_to_reminder_command() {
        // Given a TASK with both bounds set: the reminder due date must be the start.
        CoreExecutable task = executable("TASK", "DONE", START, END, "HyperBrain");

        // When
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, task, Operation.UPDATED, "EK-1", ROUTING);

        // Then
        assertThat(command).isPresent();
        assertThat(command.get()).usingRecursiveComparison().isEqualTo(new WriteCommand(
            COMMAND_ID, CommandType.REMINDER, Operation.UPDATED, "EK-1",
            new ReminderPayload("Buy groceries", "2L milk", START, true, 0, "", "HyperBrain")));
    }

    @Test
    @DisplayName("HABIT and LEAD_MEASURE also map to REMINDER commands")
    void habit_and_lead_measure_map_to_reminder() {
        for (String type : new String[] {"HABIT", "LEAD_MEASURE"}) {
            CoreExecutable executable = executable(type, "TODO", START, null, "HyperBrain");
            Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
                COMMAND_ID, executable, Operation.CREATED, null, ROUTING);
            assertThat(command).as("type %s", type).isPresent();
            assertThat(command.get().commandType()).as("type %s", type).isEqualTo(CommandType.REMINDER);
            assertThat(((ReminderPayload) command.get().payload()).dueDate()).isEqualTo(START);
        }
    }

    @Test
    @DisplayName("BUYING maps to a REMINDER pinned to the 'Compras' list, ignoring source_calendar")
    void buying_maps_to_reminder_in_shopping_list() {
        // Given a BUYING item whose source_calendar is some other list.
        CoreExecutable buying = executable("BUYING", "TODO", null, null, "Personal");

        // When
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, buying, Operation.CREATED, null, ROUTING);

        // Then it is a reminder pinned to the dedicated shopping list, not "Personal".
        assertThat(command).isPresent();
        assertThat(command.get()).usingRecursiveComparison().isEqualTo(new WriteCommand(
            COMMAND_ID, CommandType.REMINDER, Operation.CREATED, null,
            new ReminderPayload("Buy groceries", "2L milk", null, false, 0, "", "Compras")));
    }

    @Test
    @DisplayName("LEARNING_SESSION maps to a CALENDAR_EVENT command")
    void learning_session_maps_to_calendar_event() {
        CoreExecutable session = executable("LEARNING_SESSION", "TODO", START, END, "Study");

        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, session, Operation.CREATED, null, ROUTING);

        assertThat(command).isPresent();
        assertThat(command.get().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        CalendarEventPayload payload = (CalendarEventPayload) command.get().payload();
        assertThat(payload.startTime()).isEqualTo(START);
        assertThat(payload.endTime()).isEqualTo(END);
    }

    @Test
    @DisplayName("TASK with status other than DONE maps to completed=false")
    void task_not_done_maps_to_not_completed() {
        // Given
        CoreExecutable task = executable("TASK", "TODO", null, null, null);

        // When
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, task, Operation.CREATED, null, ROUTING);

        // Then
        assertThat(command).isPresent();
        ReminderPayload payload = (ReminderPayload) command.get().payload();
        assertThat(payload.completed()).isFalse();
        assertThat(payload.dueDate()).isNull();
        assertThat(payload.listName()).isEqualTo("Reminders");
    }

    @Test
    @DisplayName("ADR-040 D4: a FAILED reminder is written back CHECKED OFF — closed in Apple, never deleted")
    void failed_reminder_is_written_back_as_completed() {
        // Given: the day-close sweep closed yesterday's habit as a sanctioned miss.
        CoreExecutable habit = executable("HABIT", "FAILED", START, null, "Rutinas");

        // When
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, habit, Operation.UPDATED, "ek-1", ROUTING);

        // Then: it stops showing among the active reminders, and it is an UPDATE, not a DELETE.
        assertThat(command).isPresent();
        assertThat(command.get().operation()).isEqualTo(Operation.UPDATED);
        assertThat(command.get().commandType()).isEqualTo(CommandType.REMINDER);
        ReminderPayload payload = (ReminderPayload) command.get().payload();
        assertThat(payload.completed()).isTrue();
        assertThat(payload.dueDate()).isEqualTo(START);
    }

    @Test
    @DisplayName("a BUYING whose date the sweep cleared writes back a reminder with no due date, still in the shopping list")
    void dateless_buying_writes_back_without_due_date() {
        // Given: the sweep sent the purchase back to the dateless bag.
        CoreExecutable buying = executable("BUYING", "TODO", null, null, "Personal");

        // When
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, buying, Operation.UPDATED, "ek-2", ROUTING);

        // Then
        assertThat(command).isPresent();
        ReminderPayload payload = (ReminderPayload) command.get().payload();
        assertThat(payload.dueDate()).isNull();
        assertThat(payload.completed()).isFalse();
        assertThat(payload.listName()).isEqualTo("Compras");
    }

    @Test
    @DisplayName("ACTIVITY maps to a CALENDAR_EVENT command carrying start/end times")
    void activity_maps_to_calendar_event_command() {
        // Given
        CoreExecutable activity = executable("ACTIVITY", "TODO", START, END, "Personal");

        // When
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, activity, Operation.CREATED, null, ROUTING);

        // Then
        assertThat(command).isPresent();
        assertThat(command.get()).usingRecursiveComparison().isEqualTo(new WriteCommand(
            COMMAND_ID, CommandType.CALENDAR_EVENT, Operation.CREATED, null,
            new CalendarEventPayload("Buy groceries", START, END, false, "2L milk", "", "Personal", null)));
    }

    @Test
    @DisplayName("ACTIVITY without start_time is not representable (contract requires it)")
    void activity_without_start_time_is_rejected() {
        // Given
        CoreExecutable activity = executable("ACTIVITY", "TODO", null, END, "Personal");

        // When / Then
        assertThat(WriteCommandFactory.forUpsert(COMMAND_ID, activity, Operation.CREATED, null, ROUTING)).isEmpty();
    }

    @Test
    @DisplayName("TIME_BLOCK maps to a CALENDAR_EVENT command (ADR-039); no config falls back to source_calendar")
    void time_block_maps_to_calendar_event_command() {
        // Given a settled block (start_time is always present on a block)
        CoreExecutable block = executable("TIME_BLOCK", "PLANNED", START, END, null);

        // When — no calendar-name config: the empty source_calendar travels (SentinelAPI default)
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, block, Operation.UPDATED, "EK-block-1", ROUTING);

        // Then it is a time-boxed calendar event
        assertThat(command).isPresent();
        assertThat(command.get().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(command.get()).usingRecursiveComparison().isEqualTo(new WriteCommand(
            COMMAND_ID, CommandType.CALENDAR_EVENT, Operation.UPDATED, "EK-block-1",
            new CalendarEventPayload("Buy groceries", START, END, false, "2L milk", "", "", null)));
        assertThat(WriteCommandFactory.isWritable("TIME_BLOCK")).isTrue();
        assertThat(WriteCommandFactory.commandTypeForExecutableType("TIME_BLOCK"))
            .contains(CommandType.CALENDAR_EVENT);
    }

    @ParameterizedTest(name = "{0} → calendar \"{1}\"")
    @CsvSource({
        "ACTIVITY, HyperBrain",
        "LEARNING_SESSION, HyperBrain",
        "TIME_BLOCK, HyperBrain",
        "WORK, Trabajo",
        "AGENDA, DanielC"})
    @DisplayName("core#64/#65: calendar-event types route to their configured destination calendar by type")
    void calendar_event_types_route_by_configured_calendar(String type, String expectedCalendar) {
        // Given the per-type calendar routing config and an executable carrying a different source_calendar
        Map<String, String> calendarNames = Map.of(
            "ACTIVITY", "HyperBrain", "LEARNING_SESSION", "HyperBrain",
            "TIME_BLOCK", "HyperBrain", "WORK", "Trabajo", "AGENDA", "DanielC");
        CoreExecutable executable = executable(type, "TODO", START, END, "SomeOtherSource");

        // When
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, executable, Operation.CREATED, null, routingTo(calendarNames));

        // Then the configured calendar wins over source_calendar
        assertThat(command).isPresent();
        assertThat(((CalendarEventPayload) command.get().payload()).calendarName())
            .isEqualTo(expectedCalendar);
    }

    @Test
    @DisplayName("core#64: reminder types ignore the calendar map (keep their list behaviour)")
    void reminder_types_ignore_calendar_map() {
        Map<String, String> calendarNames = Map.of("TASK", "ShouldBeIgnored");
        CoreExecutable task = executable("TASK", "TODO", START, null, "Personal");

        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, task, Operation.CREATED, null, routingTo(calendarNames));

        assertThat(command).isPresent();
        assertThat(command.get().commandType()).isEqualTo(CommandType.REMINDER);
        // The reminder keeps its source_calendar list, never the calendar-event map.
        assertThat(((ReminderPayload) command.get().payload()).listName()).isEqualTo("Personal");
    }

    @Test
    @DisplayName("core#65: AGENDA is writable as a CALENDAR_EVENT routed to the 'DanielC' calendar")
    void agenda_maps_to_calendar_event_on_danielc() {
        // Given an AGENDA that was synced from a Google calendar
        CoreExecutable agenda = executable("AGENDA", "TODO", START, END, "Google");
        Map<String, String> calendarNames = Map.of("AGENDA", "DanielC");

        // When
        Optional<WriteCommand> command = WriteCommandFactory.forUpsert(
            COMMAND_ID, agenda, Operation.UPDATED, "EK-1", routingTo(calendarNames));

        // Then it is writable and lands on the configured "DanielC" calendar
        assertThat(WriteCommandFactory.isWritable("AGENDA")).isTrue();
        assertThat(WriteCommandFactory.commandTypeForExecutableType("AGENDA"))
            .contains(CommandType.CALENDAR_EVENT);
        assertThat(command).isPresent();
        assertThat(command.get().commandType()).isEqualTo(CommandType.CALENDAR_EVENT);
        assertThat(((CalendarEventPayload) command.get().payload()).calendarName())
            .isEqualTo("DanielC");
    }

    @Test
    @DisplayName("types without an Apple counterpart produce no command")
    void unsupported_types_are_rejected() {
        for (String type : new String[] {"PROJECT", "CYCLE", "UNKNOWN"}) {
            CoreExecutable executable = executable(type, "TODO", START, END, null);
            assertThat(WriteCommandFactory.forUpsert(COMMAND_ID, executable, Operation.CREATED, null, ROUTING))
                .as("type %s", type)
                .isEmpty();
            assertThat(WriteCommandFactory.isWritable(type)).as("type %s", type).isFalse();
        }
    }

    @Test
    @DisplayName("reminder and event types (incl. AGENDA since core#65) are writable; unknown is not")
    void writable_types() {
        for (String type : new String[] {"TASK", "HABIT", "LEAD_MEASURE", "BUYING",
            "ACTIVITY", "WORK", "LEARNING_SESSION", "TIME_BLOCK", "AGENDA"}) {
            assertThat(WriteCommandFactory.isWritable(type)).as("writable %s", type).isTrue();
        }
        assertThat(WriteCommandFactory.isWritable("UNKNOWN")).isFalse();
        assertThat(WriteCommandFactory.isWritable(null)).isFalse();
    }

    @Test
    @DisplayName("commandTypeForExecutableType resolves the Apple entity kind per type")
    void command_type_for_executable_type() {
        assertThat(WriteCommandFactory.commandTypeForExecutableType("TASK")).contains(CommandType.REMINDER);
        assertThat(WriteCommandFactory.commandTypeForExecutableType("HABIT")).contains(CommandType.REMINDER);
        assertThat(WriteCommandFactory.commandTypeForExecutableType("LEAD_MEASURE")).contains(CommandType.REMINDER);
        assertThat(WriteCommandFactory.commandTypeForExecutableType("BUYING")).contains(CommandType.REMINDER);
        assertThat(WriteCommandFactory.commandTypeForExecutableType("ACTIVITY")).contains(CommandType.CALENDAR_EVENT);
        assertThat(WriteCommandFactory.commandTypeForExecutableType("LEARNING_SESSION")).contains(CommandType.CALENDAR_EVENT);
        assertThat(WriteCommandFactory.commandTypeForExecutableType("TIME_BLOCK")).contains(CommandType.CALENDAR_EVENT);
        assertThat(WriteCommandFactory.commandTypeForExecutableType("AGENDA")).contains(CommandType.CALENDAR_EVENT);
        assertThat(WriteCommandFactory.commandTypeForExecutableType(null)).isEmpty();
    }

    @Test
    @DisplayName("forDelete builds a DELETED command without payload")
    void for_delete_builds_deleted_command() {
        // When
        WriteCommand command = WriteCommandFactory.forDelete(COMMAND_ID, CommandType.CALENDAR_EVENT, "EK-9");

        // Then
        assertThat(command).usingRecursiveComparison().isEqualTo(new WriteCommand(
            COMMAND_ID, CommandType.CALENDAR_EVENT, Operation.DELETED, "EK-9", null));
    }

    private static AppleRouting routingTo(Map<String, String> calendarNames) {
        return new AppleRouting(List.of(), List.of(), "Reminders", "Compras", calendarNames);
    }

    private static CoreExecutable executable(
        String type, String status, OffsetDateTime start, OffsetDateTime end, String sourceCalendar) {
        return new CoreExecutable(
            UUID.randomUUID(), USER_ID, "Buy groceries", "2L milk", type, status, start, end,
            sourceCalendar, false, null);
    }
}
