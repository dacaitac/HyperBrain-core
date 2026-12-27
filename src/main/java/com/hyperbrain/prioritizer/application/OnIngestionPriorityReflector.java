package com.hyperbrain.prioritizer.application;

import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.shared.messaging.ExternalSystem;
import com.hyperbrain.shared.outbox.OutboxEvent;
import com.hyperbrain.shared.outbox.OutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Central on-event priority reflection for the ingestion pipeline (#66a, ADR-020 D2). Every inbound
 * ingestion path — Notion tasks and Apple reminders/events today, any future source tomorrow —
 * delegates to {@link #reflect} <b>after</b> upserting the merged row, so the guarantee "on any
 * ingestion, recompute the priority on the persisted merged state" lives in one place instead of
 * being copied inline per service.
 *
 * <p>The rescore reads the executable straight from the persisted row, so callers must invoke this
 * only after their {@code executableRepo.upsert(...)}; running it before the upsert scores a stale
 * pre-merge snapshot (the original bug) and, for urgency, misses the freshly persisted due date.
 *
 * <p>What happens once the score is recomputed is decided <b>here</b>, keyed on the ingestion origin,
 * so the branching never leaks back into the handlers:
 * <ul>
 *   <li>The score is always recomputed and persisted ({@link RescoreResult#moved()} is the
 *       Prioritizer's own epsilon-guarded verdict).
 *   <li><b>NOTION origin:</b> a {@code source_system=SYSTEM} {@code ExecutableUpdatedEvent} is
 *       <em>always</em> staged, regardless of whether the score moved, because the Notion propagator's
 *       loop protection (RF-17) suppresses the NOTION-origin event and the SYSTEM-owned scores must
 *       still reach Notion. Its marker is {@code reflection=PRIORITY_SCORE} (scores only) by default,
 *       or {@code reflection=CANONICAL_STATE} (scores plus the {@code Status}/{@code Complete}
 *       completion projection) when the caller signals the page's completion is out of sync — so a
 *       completion the user just made flips the page's Status while free-text bursts never re-write
 *       the completion. Either marker makes the propagator PATCH only the scoped fields, so the
 *       free-text fields the user edited are never touched.
 *   <li><b>APPLE / SYSTEM origin:</b> those origins' own outbox events are propagated to Notion by
 *       the propagator (they are not loop-protected), so no extra SYSTEM event is needed. The caller
 *       may inspect the return value to decide whether the score moved.
 * </ul>
 *
 * <p><b>With {@code prioritizer.on-ingestion} off</b> nothing is rescored and no score reflection is
 * staged. The completion re-assertion still is: keeping Status and Complete consistent in Notion is
 * synchronization, not prioritization.
 *
 * <p>The SYSTEM append happens inside the caller's ingestion transaction (the append is a plain
 * {@code INSERT} on {@code outbox_events}), preserving the Transactional Outbox guarantee: the
 * persisted score and its reflection commit together or not at all.
 */
@Service
public class OnIngestionPriorityReflector {

    private static final Logger log = LoggerFactory.getLogger(OnIngestionPriorityReflector.class);

    private static final String EXECUTABLE_AGGREGATE = "CORE_EXECUTABLE";
    private static final String EXECUTABLE_UPDATED_EVENT = "ExecutableUpdatedEvent";
    private static final String SYSTEM_SOURCE = "SYSTEM";
    // The "reflection":"PRIORITY_SCORE" marker makes the NotionEventPropagator PATCH only the
    // SYSTEM-owned scores (never the full page) and skip the outbound human-edit pre-read: the user
    // never edits scores, so a manual-edit burst can never collide with it. This is the default
    // reflection staged on every NOTION ingestion.
    private static final String SCORE_REFLECTION_PAYLOAD =
        "{\"operation\":\"UPDATED\",\"reflection\":\"PRIORITY_SCORE\"}";
    // The "reflection":"CANONICAL_STATE" marker additionally re-asserts the completion projection
    // (Status + Complete) so a completion made in Notion flips its own page's Status past the RF-17
    // loop guard. It is staged ONLY when the completion is out of sync with what the page carries
    // (see NotionTaskSyncService), so a burst of free-text edits never re-writes the completion
    // fields — it keeps the burst surface on the human-owned Complete checkbox as small as possible.
    private static final String CANONICAL_REFLECTION_PAYLOAD =
        "{\"operation\":\"UPDATED\",\"reflection\":\"CANONICAL_STATE\"}";

    private final PrioritizerService prioritizerService;
    private final OutboxRepository outboxRepo;
    private final FeatureFlags features;

    public OnIngestionPriorityReflector(PrioritizerService prioritizerService,
                                        OutboxRepository outboxRepo,
                                        FeatureFlags features) {
        this.prioritizerService = prioritizerService;
        this.outboxRepo = outboxRepo;
        this.features = features;
    }

    /**
     * Recomputes the executable's Priority Score on its persisted merged state and stages the
     * outbound reflection appropriate to the ingestion origin (see the class documentation). Must
     * be called after the merged row has been upserted, inside the ingestion transaction.
     *
     * <p>APPLE/SYSTEM origins stage nothing: their own outbox events are already propagated to Notion
     * (they are not loop-protected). This 2-arg form is for those origins — it never re-asserts the
     * completion, since a completion arriving from Apple full-mirrors to Notion through the normal,
     * burst-guarded write-back.
     *
     * @param executableId the just-upserted executable to rescore
     * @param origin       the external system that produced the inbound change; decides whether a
     *                     SYSTEM reflection event is staged
     * @return {@code true} if a SYSTEM {@code ExecutableUpdatedEvent} was staged (NOTION origin
     *         only), {@code false} otherwise
     */
    public boolean reflect(UUID executableId, ExternalSystem origin) {
        return reflect(executableId, origin, false);
    }

    /**
     * Recomputes the executable's Priority Score on its persisted merged state and stages the
     * outbound reflection appropriate to the ingestion origin. Must be called after the merged row
     * has been upserted, inside the ingestion transaction.
     *
     * <p>For NOTION origin a {@code source_system=SYSTEM} {@code ExecutableUpdatedEvent} is
     * <em>always</em> staged (the NOTION-origin event alone cannot reach Notion — RF-17 loop
     * protection suppresses it — so the SYSTEM-owned scores must be re-asserted regardless of whether
     * the score moved). Its marker decides the field scope:
     * <ul>
     *   <li>{@code reflection=PRIORITY_SCORE} (default) re-asserts only the scores.
     *   <li>{@code reflection=CANONICAL_STATE} additionally re-asserts the completion projection
     *       ({@code Status} + {@code Complete}); staged only when {@code reAssertCompletion} is set,
     *       i.e. Notion's page carries a completion out of sync with the canonical one, so a
     *       completion the user just made flips the page's Status. Restricting it to that case keeps
     *       free-text edit bursts from ever re-writing the human-owned {@code Complete} checkbox.
     * </ul>
     * For APPLE/SYSTEM origin no extra event is staged.
     *
     * @param executableId      the just-upserted executable to rescore
     * @param origin            the external system that produced the inbound change
     * @param reAssertCompletion whether to also re-assert Status/Complete onto Notion (NOTION origin
     *                          only); pass {@code true} when the page's completion is out of sync with
     *                          the canonical row
     * @return {@code true} if a SYSTEM {@code ExecutableUpdatedEvent} was staged (NOTION origin
     *         only), {@code false} otherwise
     */
    public boolean reflect(UUID executableId, ExternalSystem origin, boolean reAssertCompletion) {
        boolean rescoring = features.isEnabled(Feature.PRIORITY_ON_INGESTION);
        boolean scoreMoved = rescoring && prioritizerService.rescore(executableId).moved();
        if (mirrorsOwnChangeToNotion(origin)) {
            // APPLE/SYSTEM origins: their own outbox events are propagated to Notion by the
            // propagator — no extra SYSTEM event is needed. The score is still persisted above.
            return false;
        }
        if (!rescoring && !reAssertCompletion) {
            return false;
        }
        String payload = reAssertCompletion ? CANONICAL_REFLECTION_PAYLOAD : SCORE_REFLECTION_PAYLOAD;
        outboxRepo.append(new OutboxEvent(UUID.randomUUID(), EXECUTABLE_AGGREGATE,
            executableId.toString(), EXECUTABLE_UPDATED_EVENT, payload, SYSTEM_SOURCE,
            OffsetDateTime.now()));
        log.debug("Staged SYSTEM reflection for executable {} ({} ingestion, score moved={}, "
            + "completion re-asserted={})", executableId, origin, scoreMoved, reAssertCompletion);
        return true;
    }

    /**
     * Whether an ingestion of this origin already mirrors its own change to Notion. Only NOTION
     * ingestion does not: the Notion propagator suppresses events of its own origin (RF-17), so
     * without an explicit SYSTEM event the Core state would never reach Notion. Every other origin's
     * event is propagated to Notion, which re-reads the row and carries the state along.
     */
    private static boolean mirrorsOwnChangeToNotion(ExternalSystem origin) {
        return origin != ExternalSystem.NOTION;
    }
}
