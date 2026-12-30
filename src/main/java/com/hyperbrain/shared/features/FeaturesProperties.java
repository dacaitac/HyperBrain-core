package com.hyperbrain.shared.features;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Typed image of {@code features.yml}, node by node. Holds no default: {@link FeatureEnvironmentGuard}
 * stops the startup when a key is missing or unknown, or when two features contradict each other.
 *
 * <p>Implements {@link FeatureFlags}, so a component that only asks for on/off depends on that instead.
 */
@ConfigurationProperties(prefix = FeaturesProperties.PREFIX)
public record FeaturesProperties(
    Sync sync,
    Rules rules,
    Prioritizer prioritizer,
    Planner planner,
    Telemetry telemetry,
    Cognitive cognitive,
    Maintenance maintenance
) implements FeatureFlags {

    public static final String PREFIX = "app.features";

    @Override
    public boolean isEnabled(Feature feature) {
        return feature.readFrom(this);
    }

    /** A feature with nothing to tune. */
    public record Toggle(boolean enabled) {
    }

    // ── Synchronization ─────────────────────────────────────────────────────────────────────────

    public record Sync(
        AppleScope appleScope,
        Toggle notionInbound,
        Toggle notionOutbound,
        AppleInbound appleInbound,
        AppleOutbound appleOutbound,
        OutboxRelay outboxRelay,
        Toggle notionRecreateMissing,
        Toggle appleCreateUnlinked,
        Toggle notionBackfillEndpoint,
        Toggle notionFingerprintTool,
        Toggle appleLinkTool,
        FinanceNotion financeNotion
    ) {
    }

    /**
     * The reminder lists and calendars the core may read from and write to, plus the calendars it only
     * writes to; anything else is ignored.
     */
    /**
     * @param debounceMs        wait after a change before the pass, so a burst shares one
     * @param retryMs           base wait before repeating a pass with failures
     * @param since             transactions older than this are never imported
     * @param maxDeletesPerPass a pass that would delete more records of one table deletes none
     */
    public record FinanceNotion(boolean enabled, long debounceMs, long retryMs, LocalDate since, int maxDeletesPerPass) {

        public FinanceNotion {
            requirePositive("sync.finance-notion.debounce-ms", debounceMs);
            requirePositive("sync.finance-notion.retry-ms", retryMs);
            requirePositive("sync.finance-notion.max-deletes-per-pass", maxDeletesPerPass);
            Objects.requireNonNull(since, "sync.finance-notion.since is missing");
        }
    }

    public record AppleScope(List<String> reminderLists, List<String> calendars,
                             List<String> calendarsWriteOnly) {

        public boolean allowsReminderList(String name) {
            return name != null && reminderLists.contains(name);
        }
    }

    public record AppleInbound(boolean enabled, Duration echoWindow) {
    }

    /**
     * @param onCompletion        what completing a row does to its Apple item
     * @param defaultReminderList list for a reminder whose row does not say where it belongs
     * @param shoppingList        list that BUYING rows are pinned to
     * @param calendarNames       destination calendar by executable type
     */
    public record AppleOutbound(
        boolean enabled,
        OnCompletion onCompletion,
        String defaultReminderList,
        String shoppingList,
        Map<String, String> calendarNames
    ) {
    }

    /** What completing a row does to its Apple item. */
    public enum OnCompletion {
        /** The reminder is checked off; a calendar event stays where it is. */
        MARK_COMPLETED,
        /** The item is removed. */
        DELETE
    }

    public record OutboxRelay(boolean enabled, boolean listenEnabled, long pollIntervalMs, int batchSize) {

        public OutboxRelay {
            requirePositive("sync.outbox-relay.poll-interval-ms", pollIntervalMs);
            requirePositive("sync.outbox-relay.batch-size", batchSize);
        }
    }

    // ── Domain rules ────────────────────────────────────────────────────────────────────────────

    public record Rules(
        Toggle endTimeInvariant,
        Toggle completionReactivation,
        Toggle completionOutcome,
        Toggle progressRecalculation,
        Toggle recurrenceClone,
        Toggle containment,
        Toggle blockClosureRelease,
        TimeBlockExpiry timeBlockExpiry,
        Scheduled overdueSweep
    ) {
    }

    public record TimeBlockExpiry(boolean enabled, long pollIntervalMs) {

        public TimeBlockExpiry {
            requirePositive("rules.time-block-expiry.poll-interval-ms", pollIntervalMs);
        }
    }

    /** A feature that only runs on a schedule. */
    public record Scheduled(boolean enabled, String cron, ZoneId zone) {
    }

    // ── Prioritizer ─────────────────────────────────────────────────────────────────────────────

    public record Prioritizer(Toggle onIngestion, Scheduled hourlyTick) {
    }

    // ── Planner ─────────────────────────────────────────────────────────────────────────────────

    public record Planner(
        Floor floor,
        Replan replan,
        MorningDispatch morningDispatch,
        AsyncMaterialization asyncMaterialization,
        EmptyAgendaNotice emptyAgendaNotice,
        AdherenceRollup adherenceRollup
    ) {
    }

    /**
     * @param meals          the protected meal anchors, local wall-clock windows
     * @param batchBandWidth the priority-score band within which context batching applies
     */
    public record Floor(List<Meal> meals, double batchBandWidth) {
    }

    /**
     * @param start     start of the hours kept free of work
     * @param end       end of the hours kept free of work
     * @param bandStart the earliest hour the meal may slide to
     * @param bandEnd   the latest hour the meal may slide to
     */
    public record Meal(String label, LocalTime start, LocalTime end, LocalTime bandStart, LocalTime bandEnd) {

        public Meal {
            Objects.requireNonNull(label, "planner.floor.meals: label is missing");
            Objects.requireNonNull(start, "planner.floor.meals: start is missing for " + label);
            Objects.requireNonNull(end, "planner.floor.meals: end is missing for " + label);
            Objects.requireNonNull(bandStart, "planner.floor.meals: band-start is missing for " + label);
            Objects.requireNonNull(bandEnd, "planner.floor.meals: band-end is missing for " + label);
        }
    }

    public record Replan(boolean enabled, long stalenessHours) {

        public Replan {
            requirePositive("planner.replan.staleness-hours", stalenessHours);
        }
    }

    /**
     * @param leadOffsetMinutes       minutes after the estimated wake edge at which the dispatch fires
     * @param hysteresisMarginMinutes the maximum day-to-day move of the trigger against yesterday's
     * @param triggerToleranceMinutes how far past the trigger minute a tick may still fire
     */
    public record MorningDispatch(
        boolean enabled,
        String pollCron,
        ZoneId zone,
        int leadOffsetMinutes,
        int hysteresisMarginMinutes,
        int triggerToleranceMinutes
    ) {

        public MorningDispatch {
            requireNonNegative("planner.morning-dispatch.lead-offset-minutes", leadOffsetMinutes);
            requireNonNegative("planner.morning-dispatch.hysteresis-margin-minutes", hysteresisMarginMinutes);
            requirePositive("planner.morning-dispatch.trigger-tolerance-minutes", triggerToleranceMinutes);
        }
    }

    public record AsyncMaterialization(boolean enabled, int visibilityTimeoutSeconds) {

        public AsyncMaterialization {
            requirePositive("planner.async-materialization.visibility-timeout-seconds", visibilityTimeoutSeconds);
        }
    }

    public record EmptyAgendaNotice(boolean enabled, String reminderList, String title, String body) {
    }

    /**
     * @param executedMinMinutes             minutes from which a block counts as executed
     * @param abandonmentAdherenceThreshold  adherence below which a day without replans is abandoned
     */
    public record AdherenceRollup(
        boolean enabled,
        String cron,
        ZoneId zone,
        int executedMinMinutes,
        double abandonmentAdherenceThreshold
    ) {
    }

    // ── Telemetry ───────────────────────────────────────────────────────────────────────────────

    public record Telemetry(
        Toggle ingestion,
        Toggle deviceSleep,
        Toggle manualSleepScore,
        SleepScore sleepScore,
        NapRecording napRecording,
        TelemetryRetention retention
    ) {
    }

    /** Calibration of the sleep score formula. */
    public record SleepScore(
        Weights weights,
        DurationHours durationHours,
        Efficiency efficiency,
        Band deepBand,
        Band remBand,
        WasoMinutes wasoMinutes
    ) {

        /** Sub-score weights; must sum to 1.0. */
        public record Weights(double duration, double efficiency, double deep, double rem, double waso) {
        }

        /** Hours slept: 100 over [fullLower, plateauUpper]. */
        public record DurationHours(double zeroFloor, double fullLower, double plateauUpper,
                                    double oversleepSlopePerHour) {
        }

        /** Time asleep over time in bed: 0 at {@code zero}, 100 at {@code full}. */
        public record Efficiency(double zero, double full) {
        }

        /** Fraction of the night in a phase: 100 on [fullLow, fullHigh], 0 at zeroLow and zeroHigh. */
        public record Band(double zeroLow, double fullLow, double fullHigh, double zeroHigh) {
        }

        /** Minutes awake: 100 up to {@code fullMax}, 0 from {@code zero}. */
        public record WasoMinutes(double fullMax, double zero) {
        }
    }

    /**
     * @param cycleName          the user's cycle a nap belongs to
     * @param title              the title of the recorded activity
     * @param minDurationMinutes the least sleep an episode must hold to be recorded; below it the watch
     *                           is reporting a doze or the tail of a night it split in two
     */
    public record NapRecording(boolean enabled, String cycleName, String title, int minDurationMinutes) {

        public NapRecording {
            requireNonNegative("telemetry.nap-recording.min-duration-minutes", minDurationMinutes);
        }
    }

    public record TelemetryRetention(boolean enabled, String cron, ZoneId zone, int retentionDays) {

        public TelemetryRetention {
            requirePositive("telemetry.retention.retention-days", retentionDays);
        }
    }

    // ── Cognitive ───────────────────────────────────────────────────────────────────────────────

    public record Cognitive(LlmProposal llmProposal, Toggle coachVoice) {
    }

    /** @param maxDropFraction fraction of a day the LLM may drop before its proposal is refused */
    public record LlmProposal(boolean enabled, double maxDropFraction, Committee committee) {
    }

    /**
     * @param intensity      the day's productivity dial, 1 (gentle) to 100 (full throttle)
     * @param specialContext name of the day's special context
     */
    public record Committee(int intensity, String specialContext) {
    }

    // ── Maintenance ─────────────────────────────────────────────────────────────────────────────

    public record Maintenance(OutboxPurge outboxPurge) {
    }

    public record OutboxPurge(boolean enabled, String cron, ZoneId zone, int retentionDays) {

        public OutboxPurge {
            requirePositive("maintenance.outbox-purge.retention-days", retentionDays);
        }
    }

    private static void requirePositive(String key, long value) {
        if (value <= 0) {
            throw new IllegalArgumentException(key + " must be positive: " + value);
        }
    }

    private static void requireNonNegative(String key, long value) {
        if (value < 0) {
            throw new IllegalArgumentException(key + " must not be negative: " + value);
        }
    }
}
