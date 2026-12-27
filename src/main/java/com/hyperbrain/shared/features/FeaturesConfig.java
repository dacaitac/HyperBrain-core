package com.hyperbrain.shared.features;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Binds the feature tree. */
@Configuration
@EnableConfigurationProperties(FeaturesProperties.class)
public class FeaturesConfig {
}
