package com.hyperbrain.sync.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hyperbrain.core.domain.port.in.DomainChangeProcessor;
import com.hyperbrain.prioritizer.application.OnIngestionPriorityReflector;
import com.hyperbrain.shared.messaging.ExternalSystem;
import com.hyperbrain.shared.outbox.OutboxEvent;
import com.hyperbrain.shared.outbox.OutboxRepository;
import com.hyperbrain.sync.domain.model.CoreExecutable;
import com.hyperbrain.sync.domain.model.ExecutableSnapshot;
import com.hyperbrain.sync.domain.model.NotionTaskPage;
import com.hyperbrain.sync.domain.model.Operation;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.CoreExecutableRepository;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import com.hyperbrain.sync.domain.port.out.SyncSnapshotRepository;
import com.hyperbrain.sync.domain.service.NotionTaskMapper;
import com.hyperbrain.sync.domain.service.SourceAwareMerge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Inbound half of the SyncServ for the Notion Tasks database (HU-14): applies one page state
 * to the domain. Shares the idempotency design of {@link NotionCycleSyncService} — CA-28
 * upsert by mapping existence, CA-29 monotonicity guard on {@code last_edited_time}, CA-4
 * checksum discard over the canonical property map regenerated with {@link NotionTaskMapper}
 * (the HU-10 recipe, so outbound echoes match).
 *
 * <p>Write semantics (ADR-012): the page is merged onto the current row with
 * {@code SourceAwareMerge} (Notion authority fields + loss-aware projection — an untouched
 * {@code Not started} never regresses {@code PLANNED}/{@code WAITING}), the
 * {@code DomainChangeProcessor} applies derived business rules, and the final state is
 * persisted once. {@code cycle} and {@code parent} are always accepted from Notion (CA-6):
 * an unmapped cycle is imported from the Cycles database first (CA-5); an unmapped parent
 * keeps the current link with a warning — the next webhook or backfill repairs it.
 *
 * <p>Every write appends to the Transactional Outbox with {@code source_system=NOTION}: the
 * Apple propagator picks it up for ACTIVITY/TASK write-back (HU-09c) while the Notion
 * propagator's loop protection ignores it (RF-17). After the upsert it delegates to
 * {@link OnIngestionPriorityReflector} to recompute the Priority Score on the persisted merged row
 * (#66a, ADR-020) and, for this NOTION origin, stage the SYSTEM reflection when the score moved — the
 * NOTION event alone cannot reach Notion, since the propagator ignores its own origin. All appends
 * share the one ingestion transaction (Transactional Outbox). Runs inside the caller's ingestion
 * transaction.
 */
@Service
@ConditionalOnProperty(name = "app.features.sync.notion-inbound.enabled", havingValue = "true")
public class NotionTaskSyncService {

    private static final Logger log = LoggerFactory.getLogger(NotionTaskSyncService.class);

    private static final String EXTERNAL_SYSTEM = "NOTION";
    private static final String STATUS_SYNCED = "SYNCED";
    private static final String AGGREGATE_TYPE = "CORE_EXECUTABLE";
    private static final String TIME_BLOCK_TYPE = "TIME_BLOCK";

    private final CoreExecutableRepository executableRepo;
    private final SyncSnapshotRepository snapshotRepo;
    private final SyncMappingRepository syncMappingRepo;
    private final OutboxRepository outboxRepo;
    private final NotionCycleSyncService cycleSyncService;
    private final DomainChangeProcessor domainChangeProcessor;
    private final OnIngestionPriorityReflector priorityReflector;
    private final ObjectMapper objectMapper;
    private final UUID defaultUserId;

    public NotionTaskSyncService(
        CoreExecutableRepository executableRepo,
        SyncSnapshotRepository snapshotRepo,
        SyncMappingRepository syncMappingRepo,
        OutboxRepository outboxRepo,
        NotionCycleSyncService cycleSyncService,
        DomainChangeProcessor domainChangeProcessor,
        OnIngestionPriorityReflector priorityReflector,
        ObjectMapper objectMapper,
        @Value("${app.sync.default-user-id}") UUID defaultUserId
    ) {
        this.executableRepo = executableRepo;
        this.snapshotRepo = snapshotRepo;
        this.syncMappingRepo = syncMappingRepo;
        this.outboxRepo = outboxRepo;
        this.cycleSyncService = cycleSyncService;
        this.domainChangeProcessor = domainChangeProcessor;
        this.priorityReflector = priorityReflector;
        this.objectMapper = objectMapper;
        this.defaultUserId = defaultUserId;
    }

    /**
     * Applies one Tasks page state to the domain.
     *
     * @param page the parsed page
     * @return what was done with the state
     */
    public SyncOutcome apply(NotionTaskPage page) {
        Optional<SyncMapping> mapping =
            syncMappingRepo.findByExternalSystemAndId(EXTERNAL_SYSTEM, page.pageId());
        if (page.archived()) {
            return deleteMapped(page.pageId(), mapping);
        }
        if (isStale(page.lastEditedTime(), mapping)) {
            log.info("TASK page {} is stale (last_edited_time < last_synced_at); discarded (CA-29)",
                page.pageId());
            return SyncOutcome.SKIPPED_STALE;
        }

        UUID localId = mapping.map(SyncMapping::localId).orElseGet(UUID::randomUUID);
        ExecutableSnapshot current = mapping.isPresent()
            ? snapshotRepo.findExecutable(localId).orElse(null)
            : null;
        UUID cycleId = cycleSyncService.resolveOrImport(page.cycleRelationId());
        ResolvedRelation relation = resolveParentOrContainer(page.parentRelationId());
        ExecutableSnapshot merged = SourceAwareMerge.mergeNotionTask(current, page, localId,
            defaultUserId, cycleId, relation.parentId(), relation.containerId());

        // Inbound-only properties are not part of the outbound checksum, so they are stored before
        // the echo check. Without a row (deleted elsewhere) there is nothing to attach them to.
        if (current != null) {
            storeInboundOnly(localId, page);
        }

        // CA-4 echo check runs on the pre-rules snapshot so that stateful domain rules
        // (specifically RecurrenceCloneRule / DR-04) never fire on Notion echoes.
        // Rationale: the stored checksum was produced by NotionEventPropagator from the same
        // Notion-authority fields that SourceAwareMerge copies into `merged`, so the comparison
        // is valid for genuine echoes. When Core-authority fields (e.g. priority_score) diverged
        // since the last write, the check produces a false non-match — those echoes fall through
        // to the normal UPDATED path, which is correct (the score needs to propagate back).
        // Critical scenario blocked by this ordering: after a DONE entity is deleted from Apple
        // (handleDeleted removes the core_executable row), a late Notion webhook arrives with
        // current=null and merged=DONE; without this guard RecurrenceCloneRule fires
        // (becameDone(null, DONE)=true) and creates a spurious clone. With the guard, the stored
        // DONE checksum matches and the event is correctly discarded.
        Map<String, Object> preRulesProps =
            NotionTaskMapper.map(merged, page.cycleRelationId(), page.parentRelationId());
        if (mapping.isPresent()
            && ChecksumSupport.matches(mapping.get().lastKnownChecksum(), page.pageId(),
                preRulesProps, objectMapper)) {
            log.debug("TASK page {} unchanged (checksum match); discarded (CA-4)", page.pageId());
            return SyncOutcome.SKIPPED_ECHO;
        }

        ExecutableSnapshot snapshot =
            domainChangeProcessor.process(current, merged, ExternalSystem.NOTION);
        Map<String, Object> canonicalProps =
            NotionTaskMapper.map(snapshot, page.cycleRelationId(), page.parentRelationId());

        // A page can miss the checksum and still say what the row already says (e.g. the mapping has no
        // checksum yet): then only the mapping is refreshed, and nobody downstream is notified.
        boolean changed = !snapshot.sameStateAs(current);
        if (changed) {
            executableRepo.upsert(snapshot);
        }
        storeInboundOnly(localId, page);
        String checksum = ChecksumSupport.compute(page.pageId(), canonicalProps, objectMapper);
        OffsetDateTime syncedAt = page.lastEditedTime() != null ? page.lastEditedTime() : OffsetDateTime.now();
        Operation operation = mapping.isEmpty() ? Operation.CREATED : Operation.UPDATED;
        if (mapping.isEmpty()) {
            syncMappingRepo.insert(new SyncMapping(UUID.randomUUID(), defaultUserId, localId,
                EXTERNAL_SYSTEM, page.pageId(), checksum, STATUS_SYNCED, syncedAt));
        } else {
            syncMappingRepo.update(new SyncMapping(mapping.get().id(), mapping.get().userId(), localId,
                EXTERNAL_SYSTEM, page.pageId(), checksum, STATUS_SYNCED, syncedAt));
        }
        if (changed) {
            appendOutbox(localId, page.pageId(), snapshot.type(), snapshot.sourceCalendar(),
                operation == Operation.CREATED ? "ExecutableCreatedEvent" : "ExecutableUpdatedEvent",
                operation);
        }
        // Recompute the priority on the just-upserted merged row and stage the NOTION-origin SYSTEM
        // reflection (RF-17: the NOTION event itself cannot reach Notion). It re-asserts Status +
        // Complete onto the page ONLY when the page's completion is out of sync with the canonical
        // row — i.e. the user toggled the Complete checkbox (or Status) and the derived DONE-ness no
        // longer matches what the page shows. Restricting it to that case keeps a burst of free-text
        // edits from ever re-writing the human-owned Complete checkbox; otherwise it is score-only.
        // ADR-039: the derived Complete checkbox mirrors isClosed (DONE or FAILED), and the
        // Status option must match the exact canonical projection (Done/Failed distinct). Either
        // drift re-asserts Status + Complete onto the page (CANONICAL_STATE reflection).
        boolean canonicalClosed = NotionTaskMapper.isClosed(snapshot.status());
        String canonicalStatusName = NotionTaskMapper.mapStatus(snapshot.status());
        boolean completionOutOfSync =
            !canonicalStatusName.equals(page.statusName())
            || canonicalClosed != Boolean.TRUE.equals(page.complete());
        priorityReflector.reflect(localId, ExternalSystem.NOTION, completionOutOfSync);
        log.info("TASK page {} ({}) persisted as executable {}", page.pageId(), operation, localId);
        return operation == Operation.CREATED ? SyncOutcome.CREATED : SyncOutcome.UPDATED;
    }

    /**
     * Removes the executable mapped to a page that is archived, trashed or no longer
     * accessible, plus its mapping; the Apple write-back deletes the mapped satellite entity
     * downstream (CA-7).
     *
     * @param pageId normalized Notion page id
     * @return {@link SyncOutcome#DELETED}, also when there was nothing to delete
     */
    public SyncOutcome deleteByExternalId(String pageId) {
        return deleteMapped(pageId,
            syncMappingRepo.findByExternalSystemAndId(EXTERNAL_SYSTEM, pageId));
    }

    private SyncOutcome deleteMapped(String pageId, Optional<SyncMapping> mapping) {
        if (mapping.isEmpty()) {
            log.debug("TASK page {} has no mapping; DELETE needs no effect", pageId);
            return SyncOutcome.DELETED;
        }
        UUID localId = mapping.get().localId();
        // The executable type travels in the outbox payload so the Apple propagator can derive
        // the WriteCommand type (REMINDER vs CALENDAR_EVENT) after the row is gone.
        // The list it came from travels too: it decides whether the Apple entity may be touched.
        Optional<CoreExecutable> executable = executableRepo.findById(localId);
        executableRepo.deleteById(localId);
        syncMappingRepo.deleteByExternalSystemAndId(EXTERNAL_SYSTEM, pageId);
        appendOutbox(localId, pageId, executable.map(CoreExecutable::type).orElse(null),
            executable.map(CoreExecutable::sourceCalendar).orElse(null),
            "ExecutableDeletedEvent", Operation.DELETED);
        log.info("TASK page {} deleted (executable {})", pageId, localId);
        return SyncOutcome.DELETED;
    }

    /**
     * Resolves the overloaded {@code Parent Task} relation (ADR-039, Daniel 2026-08-06) into either
     * a parent-task link or a containment link, dispatching by the resolved executable's type:
     * a {@code TIME_BLOCK} target means the task was dropped into that block ({@code container_block_id});
     * any other type is a normal subtask ({@code parent_id}). An absent or unmapped relation yields
     * {@link ResolvedRelation#NONE} — the merge then detaches (absent) or keeps the current links
     * (present-but-unmapped, repaired by the next webhook).
     *
     * @param externalId the {@code Parent Task} relation page id, or null
     * @return which local link the relation resolves to
     */
    /** Notion {@code Effort} is minutes; an empty or negative value keeps what is stored. */
    private void storeInboundOnly(UUID localId, NotionTaskPage page) {
        executableRepo.updateTrackingFields(localId, page.blocked(), page.keep(),
            page.finishedOn(), page.ticketRef());
        if (page.effortScore() != null && page.effortScore() >= 0) {
            executableRepo.updateEstimatedMinutes(localId, (int) Math.round(page.effortScore()));
        }
    }

    private ResolvedRelation resolveParentOrContainer(String externalId) {
        if (externalId == null) {
            return ResolvedRelation.NONE;
        }
        Optional<SyncMapping> mapping =
            syncMappingRepo.findByExternalSystemAndId(EXTERNAL_SYSTEM, externalId);
        if (mapping.isEmpty()) {
            log.warn("Parent Task relation page {} is not mapped yet; links kept", externalId);
            return ResolvedRelation.NONE;
        }
        UUID targetLocalId = mapping.get().localId();
        String targetType = executableRepo.findById(targetLocalId)
            .map(CoreExecutable::type)
            .orElse(null);
        return TIME_BLOCK_TYPE.equals(targetType)
            ? new ResolvedRelation(null, targetLocalId)
            : new ResolvedRelation(targetLocalId, null);
    }

    /**
     * The local link a {@code Parent Task} relation resolves to: at most one of the two is non-null
     * (a normal parent, or a TIME_BLOCK container); both null means detach or keep (ADR-039).
     */
    private record ResolvedRelation(UUID parentId, UUID containerId) {
        static final ResolvedRelation NONE = new ResolvedRelation(null, null);
    }

    private void appendOutbox(UUID localId, String pageId, String executableType, String sourceCalendar,
                              String eventType, Operation operation) {
        ObjectNode payload = objectMapper.createObjectNode()
            .put("external_id", pageId)
            .put("operation", operation.name());
        if (executableType != null) {
            payload.put("type", executableType);
        }
        if (sourceCalendar != null) {
            payload.put("source_calendar", sourceCalendar);
        }
        outboxRepo.append(new OutboxEvent(UUID.randomUUID(), AGGREGATE_TYPE, localId.toString(),
            eventType, payload.toString(), EXTERNAL_SYSTEM, OffsetDateTime.now()));
    }

    /**
     * CA-29 monotonicity guard. Strictly-older only: Notion truncates {@code last_edited_time}
     * to the minute, so successive edits within the same minute share one timestamp — an equal
     * timestamp must fall through to the checksum discard (CA-4), or those edits are lost.
     */
    private static boolean isStale(OffsetDateTime lastEditedTime, Optional<SyncMapping> mapping) {
        return mapping.isPresent()
            && lastEditedTime != null
            && mapping.get().lastSyncedAt() != null
            && lastEditedTime.isBefore(mapping.get().lastSyncedAt());
    }
}
