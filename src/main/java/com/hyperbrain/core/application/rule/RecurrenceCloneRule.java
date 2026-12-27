package com.hyperbrain.core.application.rule;

import com.hyperbrain.core.application.event.ExecutableOutboxEvents;
import com.hyperbrain.core.domain.model.BlockWindow;
import com.hyperbrain.core.domain.model.CompletionState;
import com.hyperbrain.core.domain.port.out.ExecutableStateRepository;
import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.shared.messaging.ExternalSystem;
import com.hyperbrain.shared.outbox.OutboxRepository;
import com.hyperbrain.sync.domain.model.ExecutableSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;

/*
 * Design pattern: Chain of Responsibility link
 * Reason: plugs into the DomainChangeProcessor chain without modifying the existing links;
 * the side effects (upsert + outbox) run inside the caller's ingestion transaction so the
 * clone is always consistent with its parent.
 */

/**
 * DR-04 — Recurrence cloning for any executable with {@code frequency > 0}.
 *
 * <p>When an executable with {@code frequency > 0} transitions to a <b>closed</b> status —
 * {@code DONE} or {@code FAILED} alike (ADR-039 never-miss-twice: a sanctioned miss still
 * schedules the next occurrence) — a clone is persisted immediately with
 * {@code start_time = original.start_time + frequency days} and
 * {@code end_time = original.end_time + frequency days} (null if the original had no end time),
 * and {@code status = TODO}. The clone carries the same user, parent, cycle, type, effort,
 * profile scales, recurrence metadata and the streak pair (copied after the closure outcome
 * updated it, so the chain survives cloning) — priority and urgency scores are left null for
 * the Prioritizer tick to recompute (ADR-020 D2).
 *
 * <p>An {@code ExecutableCreatedEvent} with {@code source_system = SYSTEM} is appended to the
 * Transactional Outbox so that both {@code NotionEventPropagator} and {@code AppleEventPropagator}
 * mirror the new recurrence to their respective satellites. The event deliberately uses
 * {@code SYSTEM} origin so the Notion propagator's loop guard does not block it (RF-17): the
 * original task change arrived from Notion (or Apple), but the clone is a SYSTEM derivation.
 *
 * <p><b>The clone is born with a block of its own day (ADR-040 D12).</b> Until now it was born with
 * none, deliberately: inheriting the original's block let the hard copy re-stamp that block's window
 * over the {@code +frequency} date, a corruption that reasserted itself on every ingestion. This does
 * not revert that fix, it completes it — the clone does <b>not</b> inherit the expired block; it gets
 * one that belongs to the day it is due, so the hard copy stamps the right date. If a block already
 * holds the same template band on that day it joins it, because without that rule every recurring
 * occurrence would fabricate a block of its own and the day would be a wall again. Sameness is the
 * <em>slot</em>: the name is the intelligent layer's to change and the membership changes daily, while
 * the slot is the very key that already identifies a block across regenerations.
 *
 * <p>Guards: skipped when the executable is system-generated ({@code systemGenerated = true}),
 * when {@code frequency} is null or non-positive, or when the status did not transition to a
 * closed one in this ingestion (idempotency — re-ingesting an already-closed row never
 * double-clones). The rule is uniform across every type, {@code AGENDA} included: any executable
 * with a {@code frequency} clones its next occurrence on closure, regardless of type.
 */
@Component
public class RecurrenceCloneRule extends SwitchableRule {

    private static final Logger log = LoggerFactory.getLogger(RecurrenceCloneRule.class);

    private static final String TODO = "TODO";

    private final ExecutableStateRepository stateRepo;
    private final OutboxRepository outboxRepo;

    public RecurrenceCloneRule(ExecutableStateRepository stateRepo,
                               OutboxRepository outboxRepo,
                               FeatureFlags features) {
        super(Feature.RECURRENCE_CLONE, features);
        this.stateRepo = stateRepo;
        this.outboxRepo = outboxRepo;
    }

    @Override
    protected ExecutableSnapshot applyRule(ExecutableSnapshot previous, ExecutableSnapshot merged,
                                           ExternalSystem origin) {
        if (merged.systemGenerated() || !hasFrequency(merged) || !becameClosed(previous, merged)) {
            return merged;
        }
        ExecutableSnapshot clone = withContainer(buildClone(merged), containerForClone(merged));
        stateRepo.upsertExecutable(clone);
        stateRepo.copyStreaks(merged.id(), clone.id());
        appendCreatedEvent(clone);
        log.info("Executable {} closed as {}; cloned as {} (frequency {} days, next due {})",
            merged.id(), merged.status(), clone.id(), merged.frequency().longValue(),
            clone.startTime());
        return merged;
    }

    /**
     * The block the clone is born inside, or null when the original was not contained (a task nobody
     * had placed stays unplaced — the planner will pick it up on its day).
     *
     * <p>Reuse first: a block already holding the same band on the clone's day takes it. Otherwise the
     * original's window is carried forward by the same number of days the clone itself moved, so the
     * new block belongs to the clone's day by construction and the hard copy stamps a date that agrees
     * with it. A block with no slot is not carried forward: it cannot be matched to a band, and
     * inventing one would put the clone under a window it never belonged to.
     */
    private UUID containerForClone(ExecutableSnapshot original) {
        UUID containerId = original.containerBlockId();
        if (containerId == null || original.startTime() == null) {
            return null;
        }
        Optional<BlockWindow> source = stateRepo.findBlockWindow(containerId);
        if (source.isEmpty() || source.get().templateSlotId() == null) {
            return null;
        }
        BlockWindow block = source.get();
        long days = original.frequency().longValue();
        ZoneId zone = stateRepo.findUserZone(original.userId());
        LocalDate cloneDay = original.startTime().plusDays(days).atZoneSameInstant(zone).toLocalDate();

        Optional<UUID> existing = stateRepo.findBlockOnDayBySlot(
            original.userId(), block.templateSlotId(),
            cloneDay.atStartOfDay(zone).toOffsetDateTime(),
            cloneDay.plusDays(1).atStartOfDay(zone).toOffsetDateTime());
        if (existing.isPresent()) {
            log.info("Clone of {} joins the block already holding {} on {}",
                original.id(), block.templateSlotId(), cloneDay);
            return existing.get();
        }
        BlockWindow carried = block.shiftedBy(UUID.randomUUID(), days);
        stateRepo.insertBlock(carried);
        log.info("Clone of {} opens block {} for {} on {}",
            original.id(), carried.blockId(), block.templateSlotId(), cloneDay);
        return carried.blockId();
    }

    private static ExecutableSnapshot withContainer(ExecutableSnapshot clone, UUID containerId) {
        if (containerId == null) {
            return clone;
        }
        return new ExecutableSnapshot(
            clone.id(), clone.userId(), clone.parentId(), clone.cycleId(),
            clone.name(), clone.description(), clone.type(), clone.status(),
            clone.priorityScore(), clone.urgencyScore(), clone.effortScore(),
            clone.isImportant(), clone.frequency(),
            clone.startTime(), clone.endTime(), clone.sourceCalendar(),
            clone.energyDrain(), clone.mentalLoad(), clone.impact(),
            clone.systemGenerated(), containerId);
    }

    private static boolean hasFrequency(ExecutableSnapshot s) {
        return s.frequency() != null && s.frequency() > 0;
    }

    private static boolean becameClosed(ExecutableSnapshot previous, ExecutableSnapshot merged) {
        return CompletionState.isClosed(merged.status())
            && (previous == null || !CompletionState.isClosed(previous.status()));
    }

    private static ExecutableSnapshot buildClone(ExecutableSnapshot source) {
        OffsetDateTime nextDue = source.startTime() != null
            ? source.startTime().plusDays(source.frequency().longValue())
            : null;
        OffsetDateTime nextEndTime = source.endTime() != null
            ? source.endTime().plusDays(source.frequency().longValue())
            : null;
        return new ExecutableSnapshot(
            UUID.randomUUID(),
            source.userId(),
            source.parentId(),
            source.cycleId(),
            source.name(),
            source.description(),
            source.type(),
            TODO,
            null,
            null,
            source.effortScore(),
            source.isImportant(),
            source.frequency(),
            nextDue,
            nextEndTime,
            source.sourceCalendar(),
            source.energyDrain(),
            source.mentalLoad(),
            source.impact(),
            false,
            // Built detached; the caller then puts it inside a block OF ITS OWN DAY (ADR-040 D12).
            // What must never happen is inheriting the ORIGINAL's block: the hard copy would re-assert
            // that block's window over the +frequency date on the next ingestion, a corruption that
            // reasserts itself. A block belonging to the clone's own day has the opposite effect — the
            // copy stamps exactly the date the clone already carries.
            null);
    }

    private void appendCreatedEvent(ExecutableSnapshot clone) {
        outboxRepo.append(ExecutableOutboxEvents.created(clone.id()));
    }
}
