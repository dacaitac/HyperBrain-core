package com.hyperbrain.planner.application;

import com.hyperbrain.planner.domain.model.DeviceSleepRecord;
import com.hyperbrain.planner.domain.model.ParsedSleepDay;
import com.hyperbrain.planner.domain.model.RefusedSleepDay;
import com.hyperbrain.planner.domain.model.SleepDayReading;
import com.hyperbrain.planner.domain.model.SleepScoreInput;
import com.hyperbrain.planner.domain.model.UserCommand;
import com.hyperbrain.planner.domain.port.out.PlannerStateRepository;
import com.hyperbrain.planner.domain.port.out.SleepDumpArchive;
import com.hyperbrain.planner.domain.port.out.SleepRecordAssembler;
import com.hyperbrain.planner.domain.port.out.SleepScoreStore;
import com.hyperbrain.planner.domain.service.SleepSampleSessionParser;
import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.shared.features.FeaturesProperties;
import com.hyperbrain.shared.messaging.ProcessedMessageStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * Handles user commands from {@code user-commands.fifo} (HU-01b slice 2): the «calcular» button
 * (manual replan) and the manual Sleep Score input.
 *
 * <p>Idempotent per {@code command_id} via {@code processed_message} (SQS delivers at-least-once).
 * The whole handling runs in one transaction — mirroring {@code WriteCommandResultService} — so a
 * failure rolls back the dedup insert together with any partial effect and lets SQS redeliver.
 *
 * <p><b>Replan.</b> Reuses the delivery-slice path: the same {@link AgendaGenerationService} the
 * morning scheduler drives, but with {@code fromNow = true} and the command's {@code occurred_at}
 * as the reference instant (replan from when the user pressed the button). The regenerated blocks are
 * executables, so they reach Apple and Notion through the standard outbox propagators, and the
 * identity reconciliation keeps repeats convergent. Unlike the morning dispatch there is no trigger
 * minute or once-per-day guard: a manual button press always replans. <b>Staleness guard
 * (Daniel, 2026-07-11):</b> a replan whose {@code occurred_at} is older than
 * {@code planner.replan.staleness-hours} against the injected {@link Clock}
 * is discarded with a WARN — replanning from a long-gone instant (consumer backlog after downtime)
 * would plan against a stale "now". The command is still marked processed, so a redelivery of the
 * same stale command stays silent.
 *
 * <p><b>Sleep score.</b> Upserts a single {@code tel_sleep_record} row per local day through
 * {@link SleepScoreStore}, shaped so the energy resolution sees the score but the sleep-frontier
 * median never sees synthetic hours. Device precedence (Daniel, 2026-07-11): when the day is
 * already owned by a complete device record (hours + score), the manual score is discarded with a
 * WARN — see the store's contract.
 *
 * <p><b>Replan sleep enrichment (provisional bridge).</b> A {@code REPLAN_AGENDA} may carry a device
 * sleep dump (HealthKit stages forwarded by an iOS Shortcut). When present it is recorded as a
 * device record — via the shared {@link SleepRecordAssembler} + {@link SleepScoreStore}, the same
 * seam the telemetry pipeline uses — <em>before</em> replanning and inside the one dedup transaction,
 * so the replan (sync or async) sees the fresh sleep; in the async path the write commits with the
 * dedup insert before the job is emitted, so the {@code AgendaJobConsumer} reads it. The sleep write
 * is best-effort: an unscorable payload is logged and skipped without failing the replan, and it is
 * recorded even when the replan itself is dropped by the staleness guard (the night is real
 * regardless of consumer lag). The dump itself is archived raw beforehand, one row per night, so the
 * nights already scored can be recomputed if the reading of sleep changes again. Once the sleep is
 * recorded, the day's <b>naps</b> are turned into completed activities by {@link NapActivityRecorder}
 * — the same transaction, the same outbox.
 *
 * <p><b>Features.</b> The replan, its sleep enrichment, the naps and the manual score are switched
 * separately. A command with nothing left to do is discarded with a WARN.
 */
@Service
public class UserCommandService {

    private static final Logger log = LoggerFactory.getLogger(UserCommandService.class);

    private static final String DEDUP_PREFIX = "user-command:";

    private final ProcessedMessageStore processedMessageStore;
    private final AgendaGenerationService agendaGenerationService;
    private final AgendaJobEmitter agendaJobEmitter;
    private final PlannerStateRepository plannerStateRepository;
    private final SleepScoreStore sleepScoreStore;
    private final SleepRecordAssembler sleepRecordAssembler;
    private final SleepSampleSessionParser sleepSampleSessionParser;
    private final SleepDumpArchive sleepDumpArchive;
    private final NapActivityRecorder napActivityRecorder;
    private final Clock clock;
    private final Duration replanStalenessBound;
    private final FeatureFlags features;

    public UserCommandService(
        ProcessedMessageStore processedMessageStore,
        AgendaGenerationService agendaGenerationService,
        AgendaJobEmitter agendaJobEmitter,
        PlannerStateRepository plannerStateRepository,
        SleepScoreStore sleepScoreStore,
        SleepRecordAssembler sleepRecordAssembler,
        SleepSampleSessionParser sleepSampleSessionParser,
        SleepDumpArchive sleepDumpArchive,
        NapActivityRecorder napActivityRecorder,
        Clock clock,
        FeaturesProperties features
    ) {
        this.processedMessageStore = processedMessageStore;
        this.agendaGenerationService = agendaGenerationService;
        this.agendaJobEmitter = agendaJobEmitter;
        this.plannerStateRepository = plannerStateRepository;
        this.sleepScoreStore = sleepScoreStore;
        this.sleepRecordAssembler = sleepRecordAssembler;
        this.sleepSampleSessionParser = sleepSampleSessionParser;
        this.sleepDumpArchive = sleepDumpArchive;
        this.napActivityRecorder = napActivityRecorder;
        this.clock = clock;
        this.replanStalenessBound = Duration.ofHours(features.planner().replan().stalenessHours());
        this.features = features;
    }

    /**
     * Processes one user command: deduplicates by {@code command_id}, then routes by type. A
     * duplicate redelivery is logged and skipped without side effects, and so is a command whose
     * features are off.
     *
     * @param userId  the acting user (single-user MVP: the default user); never null
     * @param command the validated command; never null
     */
    @Transactional
    public void handle(UUID userId, UserCommand command) {
        if (!hasWorkToDo(command)) {
            log.warn("User command {} ({}) discarded: its feature is disabled",
                command.commandId(), command.type());
            return;
        }
        if (!processedMessageStore.markProcessed(
                DEDUP_PREFIX + command.commandId(), command.type().name())) {
            log.warn("Duplicate user command {} ({}) ignored", command.commandId(), command.type());
            return;
        }
        switch (command.type()) {
            case REPLAN_AGENDA -> replanFromNow(userId, command);
            case SLEEP_SCORE -> recordSleepScore(userId, command.sleepScore(), command.occurredAt());
        }
    }

    private boolean hasWorkToDo(UserCommand command) {
        return switch (command.type()) {
            case REPLAN_AGENDA -> features.isEnabled(Feature.REPLAN) || carriesRecordableSleep(command);
            case SLEEP_SCORE -> features.isEnabled(Feature.MANUAL_SLEEP_SCORE);
        };
    }

    private boolean carriesRecordableSleep(UserCommand command) {
        return command.sleepSession() != null && features.isEnabled(Feature.DEVICE_SLEEP);
    }

    private void replanFromNow(UUID userId, UserCommand command) {
        boolean stale = isStaleReplan(command.occurredAt());
        boolean hasSleep = carriesRecordableSleep(command);
        // Fast path: a stale replan with no sleep enrichment neither loads state nor replans — the
        // command stays marked processed so a redelivery of the same stale command stays silent.
        if (stale && !hasSleep) {
            logStaleDiscard(command);
            return;
        }

        ZoneId zone = plannerStateRepository.loadUserZone(userId);
        if (hasSleep) {
            recordDeviceSleep(userId, command, zone);
        }
        if (!features.isEnabled(Feature.REPLAN)) {
            log.warn("Replan command {} only recorded its sleep: replanning is disabled", command.commandId());
            return;
        }
        if (stale) {
            logStaleDiscard(command);
            return;
        }
        if (features.isEnabled(Feature.ASYNC_MATERIALIZATION)) {
            // Single-owner cut-over (HU-01c H2): hand the replan to ia-jobs. The enqueue commits in
            // this same dedup transaction, so a redelivery of the command neither re-emits nor
            // re-materializes, and any sleep write above is already durable before the job is read.
            LocalDate startDay = command.occurredAt().atZoneSameInstant(zone).toLocalDate();
            agendaJobEmitter.emitReplanJob(userId, startDay, zone, command.occurredAt());
            return;
        }
        agendaGenerationService.replanAcrossWindow(userId, command.occurredAt(), zone);
    }

    private boolean isStaleReplan(OffsetDateTime occurredAt) {
        return occurredAt.isBefore(OffsetDateTime.now(clock).minus(replanStalenessBound));
    }

    private void logStaleDiscard(UserCommand command) {
        log.warn("Stale replan command {} discarded: occurred_at {} is older than {}h (now {})",
            command.commandId(), command.occurredAt(), replanStalenessBound.toHours(),
            OffsetDateTime.now(clock));
    }

    /**
     * Distils the command's HealthKit dump into sleep and records <b>one row per night</b> it holds
     * (device precedence), reusing the same assembler + store the telemetry pipeline uses. The dump is
     * parsed with the user's timezone (its local strings carry none) and anchored on the command's
     * {@code occurred_at}, which decides which day the run is standing on and stands in as
     * {@code collected_at} when the dump carries no capture date.
     *
     * <p><b>Why a night at a time.</b> The daily dump carries one or two nights, but the same channel is
     * what a wide date range travels through when the score has to be recalibrated against real history;
     * reading only the anchor's night would collapse six weeks into a single row. Each night is
     * archived, scored and stored on its own, so one corrupt night is discarded without costing the
     * others. The upserts are keyed on the day (raw dump by user + sleep day, score row by wake day), so
     * re-sending an overlapping range converges instead of duplicating.
     *
     * <p><b>Each night is archived before it is read</b> (raw-first, ADR-016), through
     * {@link SleepDumpArchive}: totals alone cannot be un-collapsed, and when the way sleep is read
     * changes there has to be something left to recompute the nights from — <em>each</em> night, under
     * its own key. The archived row is then marked by the outcome — interpreted when a record was
     * written, unusable when the payload was refused — and the typed record carries its id, so a row can
     * always be traced back to the bytes it came from.
     *
     * <p><b>Only the anchor's day turns its naps into activities</b> (see
     * {@link #recordNight}). The whole sleep path is best-effort: a night nothing can be read from is
     * logged and skipped rather than failing the command, because the replan is the primary action and
     * must not be lost to a bad enrichment. Parsing and scoring are pure (no SQL), so skipping leaves no
     * partial state; a genuine store fault still propagates for retry.
     */
    private void recordDeviceSleep(UUID userId, UserCommand command, ZoneId zone) {
        List<SleepDayReading> nights = sleepSampleSessionParser.readSleepDays(
            command.sleepSession(), zone, command.occurredAt());
        if (nights.isEmpty()) {
            log.warn("Sleep dump on replan command {} held no night to record", command.commandId());
            return;
        }
        LocalDate anchorDay =
            sleepSampleSessionParser.sleepDayOf(command.sleepSession(), zone, command.occurredAt());
        for (SleepDayReading night : nights) {
            UUID archivedDumpId = sleepDumpArchive.archive(
                userId, night.samples(), night.sleepDay(), command.occurredAt());
            switch (night) {
                case RefusedSleepDay refused -> {
                    sleepDumpArchive.markUnusable(archivedDumpId);
                    log.warn("Unusable sleep of {} on replan command {} archived and skipped: {}",
                        refused.sleepDay(), command.commandId(), refused.reason());
                }
                case ParsedSleepDay parsed ->
                    recordNight(userId, parsed, zone, archivedDumpId, anchorDay, command.commandId());
            }
        }
    }

    /**
     * Records one night: its score row, the archive's interpreted mark and — only when it is the day the
     * run is standing on — its naps as completed activities.
     *
     * <p><b>Why the naps are the anchor's day alone</b> (Daniel, 2026-08-08). A nap becomes a real
     * executable with a calendar event and a Notion page, so a three-month backfill would fill the past
     * with «Siesta» entries nobody asked for. A historical night leaves a score row and its raw archive,
     * nothing else. The nap write shares this command's transaction and its failure propagates — unlike
     * the score, it is a genuine domain write and not enrichment.
     */
    private void recordNight(UUID userId, ParsedSleepDay night, ZoneId zone, UUID archivedDumpId,
                             LocalDate anchorDay, UUID commandId) {
        DeviceSleepRecord record;
        try {
            record = sleepRecordAssembler.assemble(night.sleep(), night.collectedAt(), archivedDumpId);
        } catch (IllegalArgumentException ex) {
            sleepDumpArchive.markUnusable(archivedDumpId);
            log.warn("Unscorable sleep of {} on replan command {} archived and skipped: {}",
                night.sleepDay(), commandId, ex.getMessage());
            return;
        }
        sleepScoreStore.upsertDeviceSleepRecord(userId, record, zone);
        sleepDumpArchive.markInterpreted(archivedDumpId);
        log.info("Device sleep of {} (score {}) from replan command {} recorded for user {}",
            night.sleepDay(), record.sleepScore(), commandId, userId);
        if (features.isEnabled(Feature.NAP_RECORDING) && night.sleepDay().equals(anchorDay)) {
            napActivityRecorder.record(userId, night.sleep());
        }
    }

    private void recordSleepScore(UUID userId, SleepScoreInput input, OffsetDateTime occurredAt) {
        ZoneId zone = plannerStateRepository.loadUserZone(userId);
        boolean written = sleepScoreStore.upsertDailyScore(
            userId, input.date(), input.score(), occurredAt, zone);
        if (!written) {
            log.warn("Manual sleep score {} for user {} on {} discarded: "
                + "day owned by a complete device record", input.score(), userId, input.date());
            return;
        }
        log.info("Sleep score {} recorded for user {} on {}", input.score(), userId, input.date());
    }
}
