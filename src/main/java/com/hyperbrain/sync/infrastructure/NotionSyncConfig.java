package com.hyperbrain.sync.infrastructure;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@link NotionSyncProperties}. The Notion beans themselves exist only while
 * {@code sync.notion-inbound} or {@code sync.notion-outbound} is on.
 */
@Configuration
@EnableConfigurationProperties(NotionSyncProperties.class)
public class NotionSyncConfig {
}
