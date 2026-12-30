package com.hyperbrain.shared.features;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static com.hyperbrain.shared.features.Feature.*;

/**
 * What a feature needs from others to make sense. Checked at startup so that an incoherent
 * combination is reported with the names of both features instead of misbehaving at runtime.
 */
public final class FeatureDependencies {

    /**
     * @param dependent the feature that has the requirement
     * @param anyOf     the features of which at least one must be on
     */
    public record Requirement(Feature dependent, List<Feature> anyOf) {

        String violation() {
            String needed = anyOf.stream().map(Feature::path).collect(Collectors.joining(" or "));
            return dependent.path() + " is enabled but requires " + needed + ", which is disabled";
        }
    }

    private static final List<Requirement> REQUIREMENTS = List.of(
        requires(NOTION_OUTBOUND, OUTBOX_RELAY),
        requires(APPLE_OUTBOUND, OUTBOX_RELAY),
        requires(NOTION_RECREATE_MISSING, NOTION_OUTBOUND),
        requires(APPLE_CREATE_UNLINKED, APPLE_OUTBOUND),
        requires(NOTION_BACKFILL_ENDPOINT, NOTION_INBOUND),
        requires(NOTION_FINGERPRINT_TOOL, NOTION_INBOUND),
        // Two-way by definition: it needs both directions of the Notion connection.
        requires(FINANCE_NOTION_SYNC, NOTION_INBOUND),
        requires(FINANCE_NOTION_SYNC, NOTION_OUTBOUND),

        // Both close rows, and a closed row must record its outcome and spawn its next occurrence.
        requires(OVERDUE_SWEEP, COMPLETION_OUTCOME),
        requires(OVERDUE_SWEEP, RECURRENCE_CLONE),
        requires(TIME_BLOCK_EXPIRY, COMPLETION_OUTCOME),
        requires(TIME_BLOCK_EXPIRY, RECURRENCE_CLONE),
        requires(BLOCK_CLOSURE_RELEASE, CONTAINMENT),

        requires(ASYNC_MATERIALIZATION, REPLAN, MORNING_DISPATCH),
        requires(ASYNC_MATERIALIZATION, OUTBOX_RELAY),
        requires(EMPTY_AGENDA_NOTICE, REPLAN, MORNING_DISPATCH),
        requires(EMPTY_AGENDA_NOTICE, APPLE_OUTBOUND),
        requires(LLM_PROPOSAL, REPLAN, MORNING_DISPATCH),

        requires(NAP_RECORDING, DEVICE_SLEEP));

    private FeatureDependencies() {
    }

    /** @return every requirement between features */
    public static List<Requirement> requirements() {
        return REQUIREMENTS;
    }

    static List<String> violations(FeatureFlags flags) {
        List<String> violations = new ArrayList<>();
        for (Requirement requirement : REQUIREMENTS) {
            if (flags.isEnabled(requirement.dependent())
                && requirement.anyOf().stream().noneMatch(flags::isEnabled)) {
                violations.add(requirement.violation());
            }
        }
        return violations;
    }

    private static Requirement requires(Feature dependent, Feature... anyOf) {
        return new Requirement(dependent, List.of(anyOf));
    }
}
