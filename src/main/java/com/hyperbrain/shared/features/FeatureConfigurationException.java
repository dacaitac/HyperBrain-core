package com.hyperbrain.shared.features;

import java.util.List;

/** The feature configuration cannot be honored as written; the application must not start. */
public class FeatureConfigurationException extends IllegalStateException {

    FeatureConfigurationException(List<String> problems) {
        super("Invalid feature configuration:\n  - " + String.join("\n  - ", problems));
    }
}
