package com.hyperbrain.sync.domain.service;

import com.hyperbrain.sync.domain.model.CalendarEventPayload;
import com.hyperbrain.sync.domain.model.ExecutableSnapshot;
import com.hyperbrain.sync.domain.model.NotionTaskPage;
import com.hyperbrain.sync.domain.model.ReminderPayload;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/*
 * Design pattern: Policy (pure domain service)
 * Reason: ADR-012 D1 is one write policy shared by every inbound source; keeping the
 * authority matrix and the loss-aware projection rule in a single stateless class lets the
 * Apple and Notion handlers apply identical semantics and the tests exercise the policy
 * without Spring or I/O.
 */

/**
 * Field-level merge of an inbound external state onto the current {@code core_executable}
 * row (ADR-012 D1). Ingestion never overwrites the full row; two rules apply:
 *
 * <ol>
 *   <li><b>Authority matrix</b> — each source only writes the fields its system represents.
 *       Apple: name, notes, due date, start/end (calendar events only), the completed flag and
 *       the containing list/calendar. Notion: the HU-10 mapping (including {@code Important}
 *       and {@code Frequency}) plus the planning relations (CA-6). Everything else keeps its
 *       current value — no external source ever touches a computed field.
 *   <li><b>Loss-aware projection</b> — before applying a field, the current domain value is
 *       projected to the external representation (with the same outbound mapper rules); when
 *       the projection equals what arrived, the field is unchanged and the domain value is
 *       kept. This is what stops {@code Not started} from regressing {@code PLANNED}/{@code
 *       WAITING} to {@code TODO}, an untouched Apple reminder from regressing
 *       {@code IN_PROGRESS}, and a 2000-char truncated text from clobbering the full one.
 * </ol>
 *
 * <p>A null {@code current} means the entity is new: the incoming state is interpreted with
 * the plain CREATE rules ({@link NotionTaskInboundMapper} for Notion). Thread-safe:
 * stateless, static methods only.
 */
public final class SourceAwareMerge {

    private static final String STATUS_DONE = "DONE";
    private static final String STATUS_FAILED = "FAILED";
    private static final String STATUS_TODO = "TODO";

    private SourceAwareMerge() {
    }

    /** @return true when a status is closed (DONE or FAILED) — the derived Complete checkbox (ADR-039). */
    private static boolean isClosed(String status) {
        return STATUS_DONE.equals(status) || STATUS_FAILED.equals(status);
    }

    /**
     * Merges an Apple REMINDER state onto the current row. Apple authority: name, notes,
     * due date (stored as {@code start_time} — DR-01 forbids {@code end_time} on TASK),
     * completed flag, containing list.
     *
     * <p>The due date is compared against the outbound projection {@code end_time ?? start_time}
     * so that an untouched due date never writes to the DB. When the due date changes, Apple
     * takes authority over {@code start_time}; when it is unchanged, the existing
     * {@code start_time} is preserved (protecting any Notion-owned value set by the user).
     *
     * @param current the current row joined with its profile, or null when unmapped
     * @param id      local executable id (existing mapping or a fresh UUID)
     * @param userId  owning user
     * @param p       the inbound reminder payload
     * @return the merged state to process and persist
     */
    public static ExecutableSnapshot mergeReminder(ExecutableSnapshot current, UUID id,
                                                   UUID userId, ReminderPayload p) {
        if (current == null) {
            return new ExecutableSnapshot(id, userId, null, null,
                p.title(), p.notes(), "TASK", p.completed() ? STATUS_DONE : STATUS_TODO,
                null, null, null, false, null,
                p.dueDate(), null, p.listName(), null, null, null, false, null);
        }
        OffsetDateTime dueProjection = current.endTime() != null
            ? current.endTime()
            : current.startTime();
        OffsetDateTime newStartTime = sameInstant(p.dueDate(), dueProjection)
            ? current.startTime()  // due date unchanged: preserve existing startTime
            : p.dueDate();         // due date changed: Apple takes authority over startTime
        // A reminder cannot express an end, so one that is still due at the row's start says nothing
        // about it. (For the types that must have no end, DR-01 clears it downstream.)
        OffsetDateTime newEndTime = p.dueDate() != null && sameInstant(p.dueDate(), current.startTime())
            ? current.endTime()
            : null;
        return new ExecutableSnapshot(id, userId, current.parentId(), current.cycleId(),
            p.title(), p.notes(), current.type(), mergeCompletedFlag(current.status(), p.completed()),
            current.priorityScore(), current.urgencyScore(), current.effortScore(),
            current.isImportant(), current.frequency(),
            newStartTime, newEndTime, p.listName(),
            current.energyDrain(), current.mentalLoad(), current.impact(),
            current.systemGenerated(), current.containerBlockId());
    }

    /**
     * Merges an Apple CALENDAR_EVENT state onto the current row. Apple authority: name,
     * notes, start/end and the containing calendar. The status is kept (EventKit events have
     * no completed flag — the old pipeline hard-reset it to {@code TODO}) and so is the type.
     *
     * <p>Since core#65 {@code AGENDA} is <b>bidirectional</b> exactly like {@code ACTIVITY}: the
     * user edits either side, Apple owns the calendar fields here, and the type is preserved (it is
     * Notion/mapping-owned — Apple never reclassifies AGENDA↔ACTIVITY). The write-back direction is
     * enabled in {@link WriteCommandFactory} (AGENDA → the "DanielC" calendar); this inbound merge
     * needs no AGENDA-specific branch — a calendar event is merged the same regardless of type.
     *
     * @param current the current row joined with its profile, or null when unmapped
     * @param id      local executable id (existing mapping or a fresh UUID)
     * @param userId  owning user
     * @param p       the inbound calendar event payload
     * @return the merged state to process and persist
     */
    public static ExecutableSnapshot mergeCalendarEvent(ExecutableSnapshot current, UUID id,
                                                        UUID userId, CalendarEventPayload p,
                                                        String newType) {
        if (current == null) {
            return new ExecutableSnapshot(id, userId, null, null,
                p.title(), p.notes(), newType, STATUS_TODO,
                null, null, null, false, null,
                p.startTime(), p.endTime(), p.calendarName(), null, null, null, false, null);
        }
        return new ExecutableSnapshot(id, userId, current.parentId(), current.cycleId(),
            p.title(), p.notes(), current.type(), current.status(),
            current.priorityScore(), current.urgencyScore(), current.effortScore(),
            current.isImportant(), current.frequency(),
            p.startTime(), p.endTime(), p.calendarName(),
            current.energyDrain(), current.mentalLoad(), current.impact(),
            current.systemGenerated(), current.containerBlockId());
    }

    /**
     * Merges a Notion Tasks page state onto the current row. Notion authority: the full
     * HU-10 mapping plus the planning relations (CA-6); {@code source_calendar} and any
     * computed field outside the mapping keep their current value. Lossy projections
     * (status, type, truncated texts) only apply when the arriving value differs from the
     * projection of the current one; a known relation that is not mapped yet keeps the
     * current link instead of destroying it (the next webhook repairs it).
     *
     * <p><b>Score authority (ADR-012 D1, #66a).</b> {@code priority_score} and {@code urgency_score}
     * are SYSTEM-owned computed quantities: the inbound Notion values are ignored and the current
     * domain values are pinned, so a manual edit in Notion never poisons the score (the Prioritizer is
     * the sole writer, and the outbound mirror re-asserts the domain value on the next propagation).
     * Notion {@code Effort} is expressed in minutes and feeds {@code estimated_minutes} instead.
     *
     * @param current          the current row joined with its profile, or null when unmapped
     * @param page             the parsed page
     * @param id               local executable id (existing mapping or a fresh UUID)
     * @param userId           owning user
     * @param resolvedCycleId  local cycle id resolved by the caller, or null (no relation or
     *                         unresolvable cycle)
     * @param resolvedParentId local parent id resolved by the caller, or null (no relation or
     *                         parent page not mapped yet)
     * @return the merged state to process and persist
     */
    public static ExecutableSnapshot mergeNotionTask(ExecutableSnapshot current, NotionTaskPage page,
                                                     UUID id, UUID userId,
                                                     UUID resolvedCycleId, UUID resolvedParentId,
                                                     UUID resolvedContainerId) {
        if (current == null) {
            return NotionTaskInboundMapper.toSnapshot(page, id, userId,
                resolvedCycleId, resolvedParentId, resolvedContainerId);
        }
        // ADR-039: the Parent Task relation is overloaded (Daniel, 2026-08-06). Its target is
        // resolved and typed by the caller into at most one of {resolvedParentId, resolvedContainerId}:
        //   absent relation                 → detach from both (parent + container cleared);
        //   target is a normal executable    → set parent_id, clear container_block_id;
        //   target is a TIME_BLOCK           → set container_block_id, clear parent_id;
        //   present but unmapped/typeless    → keep BOTH current links (next webhook repairs it).
        boolean relationPresent = page.parentRelationId() != null;
        UUID parentId;
        UUID containerBlockId;
        if (!relationPresent) {
            parentId = null;
            containerBlockId = null;
        } else if (resolvedParentId != null) {
            parentId = resolvedParentId;
            containerBlockId = null;
        } else if (resolvedContainerId != null) {
            parentId = null;
            containerBlockId = resolvedContainerId;
        } else {
            parentId = current.parentId();
            containerBlockId = current.containerBlockId();
        }
        String name = mergeText(current.name(), page.name());
        return new ExecutableSnapshot(id, userId, parentId, resolvedCycleId,
            name != null ? name : "",
            mergeText(current.description(), page.description()),
            mergeType(current.type(), page.typeName()),
            mergeStatus(current.status(), page.statusName(), page.complete()),
            current.priorityScore(),
            current.urgencyScore(),
            current.effortScore(),
            page.important() != null ? page.important() : current.isImportant(),
            mergeNumber(current.frequency(), page.frequency()),
            mergeInstant(current.startTime(), page.dateStart()),
            mergeInstant(current.endTime(), page.dateEnd()),
            current.sourceCalendar(),
            mergeScale(current.energyDrain(), page.energyName(), NotionSchema.ENERGY_OPTIONS),
            mergeScale(current.mentalLoad(), page.mentalLoadName(), NotionSchema.MENTAL_LOAD_OPTIONS),
            mergeScale(current.impact(), page.impactName(), NotionSchema.IMPACT_OPTIONS),
            current.systemGenerated(), containerBlockId);
    }

    /**
     * Applies the Apple completed flag with the loss-aware rule, in both directions.
     *
     * <p>{@code completed=true} projects from every closed status now that the write-back checks
     * off a {@code FAILED} reminder too (ADR-040 D4), so an <b>echo of our own closure never
     * rewrites a sanctioned miss into an achievement</b> — the richer domain status is kept. It
     * only closes a genuinely open row, and then as {@code DONE}: a human checking a reminder off
     * in Apple means "done", never "failed".
     *
     * <p>{@code completed=false} projects from every open status, so it only regresses an actual
     * closure. Unchecking a closed reminder is the reopen signal, symmetric with Notion's
     * Complete-authoritative reopen.
     */
    static String mergeCompletedFlag(String currentStatus, boolean completed) {
        if (completed) {
            return isClosed(currentStatus) ? currentStatus : STATUS_DONE;
        }
        return isClosed(currentStatus) ? STATUS_TODO : currentStatus;
    }

    /**
     * Applies a Notion status pair with the loss-aware rule: when the current status projects
     * to the same {@code Status} option and the same {@code Complete} flag, nothing changed
     * in Notion and the (richer) domain status is kept. A null option carries no information
     * and never regresses the status by itself.
     *
     * <p><b>Re-opening is Complete-authoritative.</b> Once an item is {@code DONE}, the outbound
     * canonical reflection leaves {@code Status=Done} on its page; clearing the {@code Complete}
     * checkbox is therefore the reliable re-open signal — it re-opens even though the reflected
     * {@code Status} still reads {@code Done} (the item drops to {@code TODO} here and DR-02 lifts it
     * to {@code IN_PROGRESS}). A deliberate {@code Status} change away from {@code Done} is left to the
     * loss-aware path and honored verbatim. On a not-yet-{@code DONE} item a fresh {@code Status=Done}
     * still completes (Option B, so calendar items with no {@code Complete} checkbox can be completed
     * via {@code Status}); the CREATE interpretation in
     * {@link NotionTaskInboundMapper#resolveStatus} is unchanged.
     */
    static String mergeStatus(String currentStatus, String statusName, Boolean complete) {
        // Reopen is Complete-authoritative (core#51, extended to FAILED by ADR-039): once an item
        // is closed the canonical reflection leaves Status=Done/Failed on its page, so clearing the
        // Complete checkbox is the reliable reopen signal even though Status still reads closed. It
        // drops to TODO here and DR-02 lifts a former DONE to IN_PROGRESS.
        if (Boolean.FALSE.equals(complete)
            && isClosed(currentStatus)
            && (statusName == null || isClosedNotionStatus(statusName))) {
            return STATUS_TODO;
        }
        boolean completeProjection = isClosed(currentStatus);
        boolean completeMatches = complete == null || complete == completeProjection;
        boolean statusMatches = statusName == null
            || statusName.equals(NotionTaskMapper.mapStatus(currentStatus));
        if (statusMatches && completeMatches) {
            return currentStatus;
        }
        return NotionTaskInboundMapper.resolveStatus(statusName, complete);
    }

    /** @return true when a Notion Status option maps to a closed domain status (Done or Failed). */
    private static boolean isClosedNotionStatus(String statusName) {
        String mapped = NotionTaskInboundMapper.STATUS_FROM_NOTION.get(statusName);
        return STATUS_DONE.equals(mapped) || STATUS_FAILED.equals(mapped);
    }

    /** Applies a Notion type option; null or unknown options carry no information (never guessed). */
    static String mergeType(String currentType, String typeName) {
        if (typeName == null || typeName.equals(NotionTaskMapper.mapType(currentType))) {
            return currentType;
        }
        String mapped = NotionTaskInboundMapper.TYPE_FROM_NOTION.get(typeName);
        return mapped != null ? mapped : currentType;
    }

    /**
     * Applies a Notion text with the truncation-aware rule: a value equal to the 2000-char
     * projection of the current text is an echo of it and keeps the full original.
     */
    static String mergeText(String currentText, String incomingText) {
        String projection = NotionTaskMapper.projectText(currentText);
        if (Objects.equals(blankToNull(projection), blankToNull(incomingText))) {
            return currentText;
        }
        return blankToNull(incomingText);
    }

    /**
     * Applies a Notion date bound: a parsed value on the same instant as the current one
     * keeps the current representation; anything else (including null = cleared) applies.
     */
    static OffsetDateTime mergeInstant(OffsetDateTime current, String incomingRaw) {
        OffsetDateTime incoming = NotionTaskInboundMapper.parseNotionDate(incomingRaw);
        return sameInstant(incoming, current) ? current : incoming;
    }

    /**
     * Applies a Notion number (effort, frequency): a null carries no information and keeps the
     * current value. Automation payloads may omit empty properties, so an absent number must never
     * wipe a Notion-authored value the user still has. (The SYSTEM-owned scores no longer go through
     * this path — they are pinned to the current domain value; see {@link #mergeNotionTask}.)
     */
    static Double mergeNumber(Double current, Double incoming) {
        return incoming != null ? incoming : current;
    }

    /**
     * Applies a Notion scale select: null clears (full-mirror inbound), a known option maps
     * to its 1-based index, an unknown option carries no information and keeps the current
     * scale (never guessed).
     */
    static Integer mergeScale(Integer currentValue, String optionName, List<String> options) {
        if (optionName == null) {
            return null;
        }
        int index = options.indexOf(optionName);
        if (index < 0) {
            return currentValue;
        }
        return index + 1;
    }

    private static boolean sameInstant(OffsetDateTime a, OffsetDateTime b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.isEqual(b);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
