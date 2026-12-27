package com.hyperbrain.core.application.rule;

import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.shared.messaging.ExternalSystem;
import com.hyperbrain.sync.domain.model.ExecutableSnapshot;

/**
 * A domain rule its feature switches on and off (Template Method). The check lives in the rule and not
 * in the chain because the chain is not its only caller: the overdue sweep applies some rules directly.
 * A rule that is off hands the state through untouched and writes nothing.
 */
public abstract class SwitchableRule implements DomainRule {

    private final Feature feature;
    private final FeatureFlags features;

    protected SwitchableRule(Feature feature, FeatureFlags features) {
        this.feature = feature;
        this.features = features;
    }

    @Override
    public final ExecutableSnapshot apply(ExecutableSnapshot previous, ExecutableSnapshot merged,
                                          ExternalSystem origin) {
        return features.isEnabled(feature) ? applyRule(previous, merged, origin) : merged;
    }

    /** The feature that switches this rule. */
    public final Feature feature() {
        return feature;
    }

    /** Applies the rule; same contract as {@link DomainRule#apply}. */
    protected abstract ExecutableSnapshot applyRule(ExecutableSnapshot previous, ExecutableSnapshot merged,
                                                    ExternalSystem origin);
}
