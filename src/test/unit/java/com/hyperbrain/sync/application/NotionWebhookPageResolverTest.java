package com.hyperbrain.sync.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.sync.domain.model.EntityType;
import com.hyperbrain.sync.domain.model.Operation;
import com.hyperbrain.sync.domain.model.SentinelEvent;
import com.hyperbrain.sync.domain.model.SyncMapping;
import com.hyperbrain.sync.domain.port.out.NotionPort;
import com.hyperbrain.sync.domain.port.out.SyncMappingRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("NotionWebhookPageResolver")
class NotionWebhookPageResolverTest {

    private static final String BODY = """
        {"data":{"object":"page","properties":{},"last_edited_time":"2026-12-27T19:35:00Z","from":"copy"}}
        """;

    private final NotionPort notion = mock(NotionPort.class);
    private final SyncMappingRepository mappings = mock(SyncMappingRepository.class);
    private final NotionWebhookPageResolver resolver =
        new NotionWebhookPageResolver(notion, new ObjectMapper(), mappings);

    @Test
    @DisplayName("a copy newer than what was applied is used as-is")
    void newer_copy_is_used() {
        applied("2026-12-27T19:34:00Z");

        assertThat(resolver.resolve(event()).orElseThrow().path("from").asText()).isEqualTo("copy");
        verifyNoInteractions(notion);
    }

    @Test
    @DisplayName("a copy of the same minute as what was applied is replaced by the current page")
    void same_minute_copy_is_fetched_again() {
        applied("2026-12-27T19:35:00Z");
        when(notion.retrievePage("page")).thenReturn("{\"from\":\"api\"}");

        assertThat(resolver.resolve(event()).orElseThrow().path("from").asText()).isEqualTo("api");
    }

    private void applied(String at) {
        when(mappings.findByExternalSystemAndId("NOTION", "page")).thenReturn(Optional.of(new SyncMapping(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "NOTION", "page", "c", "SYNCED",
            OffsetDateTime.parse(at))));
    }

    private static SentinelEvent event() {
        return new SentinelEvent("1", UUID.randomUUID().toString(), "NOTION", EntityType.TASK, "page",
            Operation.UPDATED, OffsetDateTime.parse("2026-12-27T19:35:10Z"), BODY);
    }
}
