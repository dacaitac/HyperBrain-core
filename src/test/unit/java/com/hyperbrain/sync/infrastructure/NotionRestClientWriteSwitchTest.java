package com.hyperbrain.sync.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.sync.domain.NotionApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("NotionRestClient: with notion-outbound off nothing can write to Notion")
class NotionRestClientWriteSwitchTest {

    @Test
    @DisplayName("creating, updating and archiving are refused before any request is sent")
    void writes_are_refused() {
        NotionSyncProperties properties = new NotionSyncProperties();
        properties.setToken("test-token");
        properties.setBaseUrl("http://localhost:1");
        NotionRestClient client = new NotionRestClient(properties, feature -> false, new ObjectMapper());

        assertRefused(() -> client.createPage("ds", Map.of()));
        assertRefused(() -> client.updatePage("page", Map.of()));
        assertRefused(() -> client.archivePage("page"));
    }

    private static void assertRefused(Runnable write) {
        assertThatThrownBy(write::run)
            .isInstanceOf(NotionApiException.class)
            .hasMessageContaining("sync.notion-outbound is off");
    }
}
