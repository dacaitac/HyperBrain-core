package com.hyperbrain.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.support.ContainersConfiguration;
import com.hyperbrain.support.DataFixture;
import com.hyperbrain.sync.application.NotionFingerprintService;
import com.hyperbrain.sync.application.SyncEventIngestionService;
import com.hyperbrain.sync.infrastructure.NotionEnvelopeNormalizer;
import com.hyperbrain.sync.infrastructure.SqsConsumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/** Fingerprints are recorded for rows that agree with their page, and no row changes in doing so. */
@SpringBootTest(properties = {
    "spring.cloud.aws.region.static=us-east-1",
    "spring.cloud.aws.credentials.access-key=test",
    "spring.cloud.aws.credentials.secret-key=test",
    "spring.flyway.enabled=true",
    "app.runtime.scheduling-enabled=false",
    "app.runtime.listeners-enabled=false",
    "app.features.sync.outbox-relay.listen-enabled=false",
    "app.features.sync.notion-fingerprint-tool.enabled=true"
})
@ImportTestcontainers(ContainersConfiguration.class)
@DisplayName("Notion fingerprint tool")
class NotionFingerprintIT {

    private static final String TASKS_DB = "1bf8bc9c5d91812b8c97e5e6450858aa";
    private static final String TASKS_SOURCE = "tasks-source";
    private static final String CYCLES_SOURCE = "cycles-source";

    private static final WireMockServer NOTION = new WireMockServer(
        WireMockConfiguration.options().dynamicPort());

    @DynamicPropertySource
    static void notionProperties(DynamicPropertyRegistry registry) {
        NOTION.start();
        registry.add("app.sync.notion.base-url", NOTION::baseUrl);
        registry.add("app.sync.notion.token", () -> "test-token");
        registry.add("app.sync.notion.tasks-database-id", () -> TASKS_DB);
        registry.add("app.sync.notion.tasks-data-source-id", () -> TASKS_SOURCE);
        registry.add("app.sync.notion.cycles-data-source-id", () -> CYCLES_SOURCE);
        registry.add("app.sync.notion.min-request-interval-ms", () -> "0");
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
    @Autowired private NotionFingerprintService fingerprints;

    private SqsConsumer consumer;
    private String pageId;

    @BeforeEach
    void loadedTaskWithoutFingerprint() throws Exception {
        consumer = new SqsConsumer(objectMapper, ingestionService, normalizer, features);
        pageId = UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update("DELETE FROM outbox_events");
        jdbcTemplate.update("DELETE FROM sync_mappings");
        jdbcTemplate.update("DELETE FROM processed_message");
        jdbcTemplate.update("DELETE FROM core_execution_profile");
        jdbcTemplate.update("DELETE FROM core_executable");
        try (var conn = jdbcTemplate.getDataSource().getConnection()) {
            DataFixture.insertSystemUser(conn);
        }
        deliverPage("Water the plants", "Not started", false, "2026-12-01T10:00:00.000Z");
        jdbcTemplate.update("UPDATE sync_mappings SET last_known_checksum = NULL");
        jdbcTemplate.update("DELETE FROM outbox_events");

        NOTION.resetAll();
        stubQuery(CYCLES_SOURCE, "");
        stubQuery(TASKS_SOURCE, """
            {"object":"page","id":"%s","last_edited_time":"2026-12-01T10:00:00.000Z",
             "archived":false,"in_trash":false,
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"Water the plants"}]},
               "Status":{"type":"status","status":{"name":"Not started"}},
               "Complete":{"type":"checkbox","checkbox":false},
               "Type":{"type":"select","select":{"name":"Task"}},
               "Date":{"type":"date","date":{"start":"2026-12-10T09:00:00.000-05:00",
                 "end":"2026-12-10T10:00:00.000-05:00"}}}}
            """.formatted(pageId));
    }

    @Test
    @DisplayName("a row that agrees with its page gets a fingerprint and stays as it was")
    void records_fingerprint_without_touching_the_row() {
        String before = tableContent();

        NotionFingerprintService.Report report = fingerprints.fingerprint(true);

        assertThat(report.matching()).isEqualTo(1);
        assertThat(report.differing()).isEmpty();
        assertThat(storedChecksum()).isNotNull();
        assertThat(tableContent()).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
    }

    @Test
    @DisplayName("without apply nothing is written")
    void dry_run_writes_nothing() {
        NotionFingerprintService.Report report = fingerprints.fingerprint(false);

        assertThat(report.matching()).isEqualTo(1);
        assertThat(storedChecksum()).isNull();
    }

    @Test
    @DisplayName("a row that says something else is reported and left without fingerprint")
    void reports_a_differing_row() {
        jdbcTemplate.update("UPDATE core_executable SET name = 'Something else'");

        NotionFingerprintService.Report report = fingerprints.fingerprint(true);

        assertThat(report.differing()).containsExactly(pageId);
        assertThat(storedChecksum()).isNull();
    }

    private static void stubQuery(String source, String pages) {
        NOTION.stubFor(post(urlPathEqualTo("/v1/data_sources/" + source + "/query"))
            .willReturn(okJson("{\"results\":[" + pages + "],\"has_more\":false}")));
    }

    private String storedChecksum() {
        return jdbcTemplate.queryForObject("SELECT last_known_checksum FROM sync_mappings", String.class);
    }

    private String tableContent() {
        return jdbcTemplate.queryForObject(
            "SELECT string_agg(to_jsonb(e)::text, chr(10) ORDER BY e.id) FROM core_executable e", String.class);
    }

    private void deliverPage(String name, String status, boolean complete, String lastEditedTime) {
        consumer.onMessage("""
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
            name, status, complete));
    }
}
