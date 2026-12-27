package com.hyperbrain.shared.features;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** Tells which features are running: once in the log at startup, and on demand in {@code /actuator/info}. */
@Component
class FeatureReport implements InfoContributor {

    private static final Logger log = LoggerFactory.getLogger(FeatureReport.class);

    private final FeatureFlags features;

    FeatureReport(FeatureFlags features) {
        this.features = features;
    }

    @EventListener(ApplicationStartedEvent.class)
    void logStates() {
        log.info("Features ON: {}", pathsThatAre(true));
        log.info("Features OFF: {}", pathsThatAre(false));
    }

    @Override
    public void contribute(Info.Builder builder) {
        Map<String, Boolean> states = new LinkedHashMap<>();
        for (Feature feature : Feature.values()) {
            states.put(feature.path(), features.isEnabled(feature));
        }
        builder.withDetail("features", states);
    }

    private String pathsThatAre(boolean enabled) {
        return Arrays.stream(Feature.values())
            .filter(feature -> features.isEnabled(feature) == enabled)
            .map(Feature::path)
            .collect(Collectors.joining(", "));
    }
}
