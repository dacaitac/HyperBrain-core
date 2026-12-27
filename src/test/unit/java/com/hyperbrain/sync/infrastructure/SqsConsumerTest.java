package com.hyperbrain.sync.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.sync.application.SyncEventIngestionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DisplayName("SqsConsumer: one queue, two satellites that are switched separately")
class SqsConsumerTest {

    private static final String TASKS_DATABASE = "1bf8bc9c5d91812b8c97e5e6450858aa";

    private static final String NOTION_EVENT = """
        {"source_system":"NOTION","message_id":"m-1","delivery_channel":"automation",
         "timestamp":"2026-12-01T10:00:00Z",
         "payload":{"source":{"type":"automation"},"data":
           {"object":"page","id":"2fa8bc9c5d9181bab3c9f2a27fa48cc9",
            "parent":{"type":"database_id","database_id":"%s"},"properties":{}}}}
        """.formatted(TASKS_DATABASE);

    private static final String APPLE_EVENT = """
        {"schema_version":"1","event_id":"e-1","source_system":"APPLE","entity_type":"REMINDER",
         "entity_id":"EK-1","operation":"DELETED","occurred_at":"2026-12-01T10:00:00Z","payload":null}
        """;

    @ParameterizedTest(name = "notion-inbound={0}, apple-inbound={1}")
    @CsvSource({"true, true", "true, false", "false, true"})
    @DisplayName("an event from a satellite whose inbound is off is acknowledged and dropped")
    void drops_events_of_a_disabled_satellite(boolean notion, boolean apple) {
        // Given
        SyncEventIngestionService ingestion = mock(SyncEventIngestionService.class);
        NotionSyncProperties properties = new NotionSyncProperties();
        properties.setTasksDatabaseId(TASKS_DATABASE);
        SqsConsumer consumer = new SqsConsumer(new ObjectMapper().findAndRegisterModules(), ingestion,
            new NotionEnvelopeNormalizer(properties),
            feature -> feature == Feature.NOTION_INBOUND ? notion : feature == Feature.APPLE_INBOUND && apple);

        // When neither throws: throwing would leave it in the queue
        consumer.onMessage(NOTION_EVENT);
        consumer.onMessage(APPLE_EVENT);

        // Then
        verify(ingestion, times((notion ? 1 : 0) + (apple ? 1 : 0))).ingest(any());
    }
}
