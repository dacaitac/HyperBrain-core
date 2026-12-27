package com.hyperbrain.sync;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.hyperbrain.shared.features.Feature;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.shared.outbox.OutboxWorker;
import com.hyperbrain.support.ContainersConfiguration;
import com.hyperbrain.support.DataFixture;
import com.hyperbrain.sync.application.SyncEventIngestionService;
import com.hyperbrain.sync.infrastructure.NotionEnvelopeNormalizer;
import com.hyperbrain.sync.infrastructure.SqsConsumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The core with {@code features.yml} exactly as shipped: only the synchronization is on. Pins what makes
 * it safe to turn on over existing data — content that did not change moves nothing — and that a change
 * made on one side still reaches the other.
 *
 * <p>Runs without the {@code integration-test} profile on purpose, because that profile turns features on.
 */
@SpringBootTest(properties = {
    "spring.cloud.aws.region.static=us-east-1",
    "spring.cloud.aws.credentials.access-key=test",
    "spring.cloud.aws.credentials.secret-key=test",
    "spring.flyway.enabled=true",
    "app.runtime.scheduling-enabled=false",
    "app.runtime.listeners-enabled=false",
    "app.features.sync.outbox-relay.listen-enabled=false"
})
@ImportTestcontainers(ContainersConfiguration.class)
@DisplayName("Sync only — the shipped configuration synchronizes and does nothing else")
class SyncOnlyIT {

    private static final String TASKS_DB = "1bf8bc9c5d91812b8c97e5e6450858aa";
    private static final String REMINDER_ID = "EKReminder-sync-only";

    private static final WireMockServer NOTION = new WireMockServer(
        WireMockConfiguration.options().dynamicPort());

    @DynamicPropertySource
    static void notionProperties(DynamicPropertyRegistry registry) {
        NOTION.start();
        registry.add("app.sync.notion.base-url", NOTION::baseUrl);
        registry.add("app.sync.notion.token", () -> "test-token");
        registry.add("app.sync.notion.tasks-database-id", () -> TASKS_DB);
        registry.add("app.sync.notion.min-request-interval-ms", () -> "0");
        registry.add("app.sync.notion.backoff-base-ms", () -> "10");
        registry.add("app.sync.notion.max-attempts", () -> "2");
    }

    @AfterAll
    static void stopServer() {
        NOTION.stop();
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private SyncEventIngestionService ingestionService;
    @Autowired private NotionEnvelopeNormalizer normalizer;
    @Autowired private FeatureFlags features;
    @Autowired private OutboxWorker outboxWorker;

    private SqsConsumer consumer;
    private String pageId;

    @BeforeEach
    void syncedTask() throws Exception {
        consumer = new SqsConsumer(objectMapper, ingestionService, normalizer, features);
        pageId = UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update("DELETE FROM outbox_events");
        jdbcTemplate.update("DELETE FROM sync_write_commands");
        jdbcTemplate.update("DELETE FROM sync_mappings");
        jdbcTemplate.update("DELETE FROM processed_message");
        jdbcTemplate.update("DELETE FROM core_execution_profile");
        jdbcTemplate.update("DELETE FROM core_executable");
        jdbcTemplate.update("DELETE FROM core_cycle");
        try (var conn = jdbcTemplate.getDataSource().getConnection()) {
            DataFixture.insertSystemUser(conn);
        }
        NOTION.resetAll();
        NOTION.stubFor(patch(anyUrl()).willReturn(okJson("{}")));

        // A task that already lives on the three sides, with the scores it had before.
        deliverPage("Water the plants", "Not started", false, "2026-12-01T10:00:00.000Z");
        jdbcTemplate.update("UPDATE core_executable SET priority_score = 0.7, urgency_score = 0.4");
        jdbcTemplate.update("""
            INSERT INTO sync_mappings (id, user_id, local_id, external_system, external_id, sync_status)
            SELECT ?, user_id, id, 'APPLE', ?, 'SYNCED' FROM core_executable
            """, UUID.randomUUID(), REMINDER_ID);
        jdbcTemplate.update("DELETE FROM outbox_events");
    }

    @Test
    @DisplayName("only the five synchronization features are on")
    void only_the_sync_is_on() {
        assertThat(Arrays.stream(Feature.values()).filter(features::isEnabled)).containsExactlyInAnyOrder(
            Feature.NOTION_INBOUND, Feature.NOTION_OUTBOUND, Feature.APPLE_INBOUND,
            Feature.APPLE_OUTBOUND, Feature.OUTBOX_RELAY);
    }

    @ParameterizedTest(name = "stored checksum: {0}")
    @NullSource
    @ValueSource(strings = "computed-by-another-version")
    @DisplayName("a webhook of a page that did not change leaves the row intact and notifies nobody")
    void unchanged_page_moves_nothing(String checksum) throws Exception {
        // Given a mapping that cannot recognize the page by its checksum
        jdbcTemplate.update(
            "UPDATE sync_mappings SET last_known_checksum = ? WHERE external_system = 'NOTION'", checksum);
        String before = tableContent();

        // When it arrives twice
        deliverPage("Water the plants", "Not started", false, "2026-12-01T10:00:00.000Z");
        deliverPage("Water the plants", "Not started", false, "2026-12-02T10:00:00.000Z");

        // Then
        assertThat(tableContent()).isEqualTo(before);
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    @DisplayName("an edit in Notion reaches Apple and is not written back to Notion")
    void notion_edit_reaches_apple() throws Exception {
        // When
        deliverPage("Water the garden", "Not started", false, "2026-12-02T10:00:00.000Z");
        drain();

        // Then
        assertThat(commandPayloads()).singleElement()
            .satisfies(payload -> assertThat(payload.path("title").asText()).isEqualTo("Water the garden"));
        assertThat(NOTION.getAllServeEvents()).isEmpty();
    }

    @Test
    @DisplayName("an edit in Reminders reaches Notion without Priority Score or Urgence")
    void reminder_edit_reaches_notion_without_scores() throws Exception {
        // When
        deliverReminder("Water the garden", false, "Reminders");
        drain();

        // Then
        List<LoggedRequest> patches = NOTION.findAll(patchRequestedFor(anyUrl()));
        assertThat(patches).hasSize(1);
        JsonNode properties = objectMapper.readTree(patches.getFirst().getBodyAsString()).path("properties");
        assertThat(properties.path("Name").path("title").get(0).path("text").path("content").asText())
            .isEqualTo("Water the garden");
        assertThat(properties.has("Priority Score")).isFalse();
        assertThat(properties.has("Urgence")).isFalse();
        assertThat(count("sync_write_commands")).isZero();
    }

    @Test
    @DisplayName("completing in Notion checks the reminder off, and its echo changes nothing")
    void completing_keeps_the_reminder() throws Exception {
        // When
        deliverPage("Water the plants", "Done", true, "2026-12-02T10:00:00.000Z");
        drain();

        // Then the reminder is updated, not deleted, and stays linked
        assertThat(jdbcTemplate.queryForObject(
            "SELECT operation FROM sync_write_commands", String.class)).isEqualTo("UPDATED");
        assertThat(commandPayloads()).singleElement()
            .satisfies(payload -> assertThat(payload.path("completed").asBoolean()).isTrue());
        assertThat(count("sync_mappings")).isEqualTo(2);

        // And when Apple reports our own write back
        String before = tableContent();
        jdbcTemplate.update("DELETE FROM outbox_events");
        deliverReminder("Water the plants", true, "Reminders");

        // Then
        assertThat(tableContent()).isEqualTo(before);
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    @DisplayName("a reminder of another list is ignored, whether it is known or not")
    void other_lists_are_ignored() {
        // Given
        String before = tableContent();

        // When
        deliverReminder("Milk", false, "Compras");
        consumer.onMessage(reminder("EKReminder-unknown", "Bread", false, "Compras"));

        // Then
        assertThat(tableContent()).isEqualTo(before);
        assertThat(count("outbox_events")).isZero();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Drains twice: a second pass proves that nothing was left pending or staged by the first. */
    private void drain() {
        outboxWorker.drainBatch();
        outboxWorker.drainBatch();
        assertThat(jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE NOT processed", Integer.class)).isZero();
    }

    private String tableContent() {
        return jdbcTemplate.queryForObject(
            "SELECT string_agg(to_jsonb(e)::text, chr(10) ORDER BY e.id) FROM core_executable e", String.class);
    }

    private List<JsonNode> commandPayloads() throws Exception {
        List<String> payloads = jdbcTemplate.queryForList(
            "SELECT payload::text FROM sync_write_commands", String.class);
        return payloads.stream().map(this::readTree).toList();
    }

    private JsonNode readTree(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private int count(String table) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private void deliverPage(String name, String status, boolean complete, String lastEditedTime)
            throws Exception {
        String envelope = """
            {"source_system":"NOTION","message_id":"%s","delivery_channel":"automation",
             "timestamp":"%s",
             "payload":{"source":{"type":"automation","automation_id":"auto-1"},"data":
              {"object":"page","id":"%s","last_edited_time":"%s","archived":false,"in_trash":false,
               "parent":{"type":"database_id","database_id":"%s"},
               "properties":{
                 "Name":{"type":"title","title":[{"plain_text":"%s"}]},
                 "Status":{"type":"status","status":{"name":"%s"}},
                 "Complete":{"type":"checkbox","checkbox":%s},
                 "Type":{"type":"select","select":{"name":"Task"}},
                 "Date":{"type":"date","date":{"start":"2026-12-10T09:00:00.000-05:00",
                   "end":"2026-12-10T10:00:00.000-05:00"}}}}}}
            """.formatted(UUID.randomUUID(), lastEditedTime, pageId, lastEditedTime, TASKS_DB,
            name, status, complete);
        // What the API answers when the core asks again for the current page
        NOTION.stubFor(get(urlEqualTo("/v1/pages/" + pageId))
            .willReturn(okJson(objectMapper.readTree(envelope).path("payload").path("data").toString())));
        consumer.onMessage(envelope);
    }

    private void deliverReminder(String title, boolean completed, String list) {
        consumer.onMessage(reminder(REMINDER_ID, title, completed, list));
    }

    private static String reminder(String entityId, String title, boolean completed, String list) {
        return """
            {"schema_version":"1","event_id":"%s","source_system":"APPLE","entity_type":"REMINDER",
             "entity_id":"%s","operation":"UPDATED","occurred_at":"2026-12-02T11:00:00-05:00",
             "payload":{"title":"%s","notes":null,"due_date":"2026-12-10T09:00:00-05:00",
               "completed":%s,"priority":0,"list_id":"EKCalendar-1","list_name":"%s","alarms":[]}}
            """.formatted(UUID.randomUUID(), entityId, title, completed, list);
    }
}
