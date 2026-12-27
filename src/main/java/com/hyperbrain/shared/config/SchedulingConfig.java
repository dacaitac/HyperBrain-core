package com.hyperbrain.shared.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Makes the registered {@code @Scheduled} methods fire. Which ones are registered depends on the
 * features; this only lets the integration tests drive each of them by hand.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.runtime.scheduling-enabled", havingValue = "true")
class SchedulingConfig {
}
