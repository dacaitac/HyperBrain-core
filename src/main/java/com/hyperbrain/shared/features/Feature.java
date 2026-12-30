package com.hyperbrain.shared.features;

import java.util.List;
import java.util.function.Predicate;

/**
 * Every feature that can be switched on and off. The constant ties the path used in
 * {@code features.yml} (and in bean conditions) to its typed value, so neither can drift alone.
 */
public enum Feature {

    NOTION_INBOUND("sync.notion-inbound", f -> f.sync().notionInbound().enabled()),
    NOTION_OUTBOUND("sync.notion-outbound", f -> f.sync().notionOutbound().enabled()),
    APPLE_INBOUND("sync.apple-inbound", f -> f.sync().appleInbound().enabled()),
    APPLE_OUTBOUND("sync.apple-outbound", f -> f.sync().appleOutbound().enabled()),
    OUTBOX_RELAY("sync.outbox-relay", f -> f.sync().outboxRelay().enabled()),
    NOTION_RECREATE_MISSING("sync.notion-recreate-missing", f -> f.sync().notionRecreateMissing().enabled()),
    APPLE_CREATE_UNLINKED("sync.apple-create-unlinked", f -> f.sync().appleCreateUnlinked().enabled()),
    NOTION_BACKFILL_ENDPOINT("sync.notion-backfill-endpoint", f -> f.sync().notionBackfillEndpoint().enabled()),
    NOTION_FINGERPRINT_TOOL("sync.notion-fingerprint-tool", f -> f.sync().notionFingerprintTool().enabled()),
    FINANCE_NOTION_SYNC("sync.finance-notion", f -> f.sync().financeNotion().enabled()),
    APPLE_LINK_TOOL("sync.apple-link-tool", f -> f.sync().appleLinkTool().enabled()),

    END_TIME_INVARIANT("rules.end-time-invariant", f -> f.rules().endTimeInvariant().enabled()),
    COMPLETION_REACTIVATION("rules.completion-reactivation", f -> f.rules().completionReactivation().enabled()),
    COMPLETION_OUTCOME("rules.completion-outcome", f -> f.rules().completionOutcome().enabled()),
    PROGRESS_RECALCULATION("rules.progress-recalculation", f -> f.rules().progressRecalculation().enabled()),
    RECURRENCE_CLONE("rules.recurrence-clone", f -> f.rules().recurrenceClone().enabled()),
    CONTAINMENT("rules.containment", f -> f.rules().containment().enabled()),
    BLOCK_CLOSURE_RELEASE("rules.block-closure-release", f -> f.rules().blockClosureRelease().enabled()),
    TIME_BLOCK_EXPIRY("rules.time-block-expiry", f -> f.rules().timeBlockExpiry().enabled()),
    OVERDUE_SWEEP("rules.overdue-sweep", f -> f.rules().overdueSweep().enabled()),

    PRIORITY_ON_INGESTION("prioritizer.on-ingestion", f -> f.prioritizer().onIngestion().enabled()),
    PRIORITY_HOURLY_TICK("prioritizer.hourly-tick", f -> f.prioritizer().hourlyTick().enabled()),

    REPLAN("planner.replan", f -> f.planner().replan().enabled()),
    MORNING_DISPATCH("planner.morning-dispatch", f -> f.planner().morningDispatch().enabled()),
    ASYNC_MATERIALIZATION("planner.async-materialization", f -> f.planner().asyncMaterialization().enabled()),
    EMPTY_AGENDA_NOTICE("planner.empty-agenda-notice", f -> f.planner().emptyAgendaNotice().enabled()),
    ADHERENCE_ROLLUP("planner.adherence-rollup", f -> f.planner().adherenceRollup().enabled()),

    TELEMETRY_INGESTION("telemetry.ingestion", f -> f.telemetry().ingestion().enabled()),
    DEVICE_SLEEP("telemetry.device-sleep", f -> f.telemetry().deviceSleep().enabled()),
    MANUAL_SLEEP_SCORE("telemetry.manual-sleep-score", f -> f.telemetry().manualSleepScore().enabled()),
    NAP_RECORDING("telemetry.nap-recording", f -> f.telemetry().napRecording().enabled()),
    TELEMETRY_RETENTION("telemetry.retention", f -> f.telemetry().retention().enabled()),

    LLM_PROPOSAL("cognitive.llm-proposal", f -> f.cognitive().llmProposal().enabled()),
    COACH_VOICE("cognitive.coach-voice", f -> f.cognitive().coachVoice().enabled()),

    OUTBOX_PURGE("maintenance.outbox-purge", f -> f.maintenance().outboxPurge().enabled());

    /** Features that keep a row's priority up to date; Notion mirrors the scores while any is on. */
    public static final List<Feature> PRIORITIZER = List.of(PRIORITY_ON_INGESTION, PRIORITY_HOURLY_TICK);

    private final String path;
    private final Predicate<FeaturesProperties> enabled;

    Feature(String path, Predicate<FeaturesProperties> enabled) {
        this.path = path;
        this.enabled = enabled;
    }

    /** @return the node's path under {@code app.features}, as written in {@code features.yml} */
    public String path() {
        return path;
    }

    /** @return the full name of the property that switches this feature */
    public String property() {
        return FeaturesProperties.PREFIX + "." + path + ".enabled";
    }

    boolean readFrom(FeaturesProperties features) {
        return enabled.test(features);
    }
}
