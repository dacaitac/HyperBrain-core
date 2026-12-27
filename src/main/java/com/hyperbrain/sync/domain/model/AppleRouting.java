package com.hyperbrain.sync.domain.model;

import java.util.List;
import java.util.Map;

/**
 * Which Apple list or calendar an executable belongs to, and whether the core may touch it.
 *
 * @param reminderLists       the reminder lists the core may read from and write to
 * @param calendars           the calendars the core may read from and write to
 * @param writeOnlyCalendars  calendars the core writes to but never reads from
 * @param defaultReminderList list for a reminder whose row does not say where it belongs; explicit so
 *                            that the satellite never falls back to whichever list the user has as default
 * @param shoppingList        list that {@code BUYING} rows are pinned to, whatever their source, so
 *                            shopping items stay together
 * @param calendarNames       destination calendar by executable type; a type that is absent keeps the
 *                            calendar it was read from
 */
public record AppleRouting(
    List<String> reminderLists,
    List<String> calendars,
    String defaultReminderList,
    String shoppingList,
    Map<String, String> calendarNames,
    List<String> writeOnlyCalendars
) {

    /** Routing where every calendar in scope is both read and written. */
    public AppleRouting(List<String> reminderLists, List<String> calendars, String defaultReminderList,
                        String shoppingList, Map<String, String> calendarNames) {
        this(reminderLists, calendars, defaultReminderList, shoppingList, calendarNames, List.of());
    }

    private static final String BUYING_TYPE = "BUYING";

    /**
     * Names the list or calendar an executable is written to.
     *
     * @param kind           whether the executable is a reminder or a calendar event in Apple
     * @param executableType the {@code core_executable.type} value
     * @param sourceCalendar the list or calendar the row was read from; null or blank when unknown
     * @return the destination; empty when a calendar type has none configured nor known
     */
    public String destinationOf(CommandType kind, String executableType, String sourceCalendar) {
        if (kind == CommandType.REMINDER) {
            if (BUYING_TYPE.equals(executableType)) {
                return shoppingList;
            }
            return isBlank(sourceCalendar) ? defaultReminderList : sourceCalendar;
        }
        String configured = calendarNames.get(executableType);
        if (!isBlank(configured)) {
            return configured;
        }
        return isBlank(sourceCalendar) ? "" : sourceCalendar;
    }

    /**
     * The type of a row created from an event the user added in that calendar: {@code AGENDA} in the
     * calendar agenda entries are written to (ADR-009), {@code ACTIVITY} anywhere else.
     */
    public String typeOfNewEvent(String calendarName) {
        return calendarName != null && calendarName.equals(calendarNames.get("AGENDA")) ? "AGENDA" : "ACTIVITY";
    }

    /** Whether the core may write to that list or calendar. */
    public boolean allows(CommandType kind, String name) {
        return name != null && (readContainers(kind).contains(name)
            || kind == CommandType.CALENDAR_EVENT && writeOnlyCalendars.contains(name));
    }

    /** Whether what Apple reports about that list or calendar is taken into the core. */
    public boolean accepts(CommandType kind, String name) {
        return name != null && readContainers(kind).contains(name);
    }

    /** Whether the core may write to any list (or calendar) at all. */
    public boolean allowsAny(CommandType kind) {
        return !readContainers(kind).isEmpty()
            || kind == CommandType.CALENDAR_EVENT && !writeOnlyCalendars.isEmpty();
    }

    /**
     * Whether a deletion reported by Apple removes the row: the counterpart of
     * {@link #allowsDeleting} restricted to what the core reads.
     */
    public boolean acceptsDeletion(CommandType kind, String executableType, String sourceCalendar) {
        String location = isBlank(sourceCalendar)
            ? destinationOf(kind, executableType, sourceCalendar)
            : sourceCalendar;
        return location.isEmpty() ? !readContainers(kind).isEmpty() : accepts(kind, location);
    }

    /**
     * Whether an Apple item may be deleted, from what the core knows of its row. Where the item was
     * read from is better evidence than where it would be written to; when neither is known the item is
     * trusted to be in scope, because only items in scope ever get linked.
     *
     * @param kind           whether the item is a reminder or a calendar event
     * @param executableType the {@code core_executable.type} value; may be null when unknown
     * @param sourceCalendar the list or calendar the row was read from; null or blank when unknown
     * @return false when the item is known to live outside the scope
     */
    public boolean allowsDeleting(CommandType kind, String executableType, String sourceCalendar) {
        String location = isBlank(sourceCalendar)
            ? destinationOf(kind, executableType, sourceCalendar)
            : sourceCalendar;
        return location.isEmpty() ? allowsAny(kind) : allows(kind, location);
    }

    /**
     * Whether what Apple reports is what the row already says, as it happens when Apple reports our own
     * write back. Finding the item in the list it was written to is part of that, even if the row does
     * not record that list; finding it in any other one means the user moved it.
     *
     * @param kind    whether the item is a reminder or a calendar event
     * @param current the row as it is; null when there is none
     * @param inbound the row as Apple's report would leave it
     * @return true when nothing needs to be persisted or announced
     */
    public boolean addsNothing(CommandType kind, ExecutableSnapshot current, ExecutableSnapshot inbound) {
        if (current == null) {
            return false;
        }
        String writtenTo = destinationOf(kind, current.type(), current.sourceCalendar());
        return writtenTo.equals(inbound.sourceCalendar())
            ? inbound.sameStateAs(current.withSourceCalendar(writtenTo))
            : inbound.sameStateAs(current);
    }

    private List<String> readContainers(CommandType kind) {
        return kind == CommandType.REMINDER ? reminderLists : calendars;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
