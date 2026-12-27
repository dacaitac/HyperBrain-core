package com.hyperbrain.shared.features;

/**
 * Answers whether a feature is switched on. Beans that exist only while their feature is on are gated
 * with a condition instead; this is for behavior that lives inside a bean several features share.
 */
@FunctionalInterface
public interface FeatureFlags {

    /**
     * @param feature the feature to look up; never null
     * @return true when the feature is on
     */
    boolean isEnabled(Feature feature);
}
