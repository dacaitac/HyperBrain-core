package com.hyperbrain.sync;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.hyperbrain.support.DataFixture;
import com.hyperbrain.support.IntegrationTest;
import com.hyperbrain.sync.application.NotionBackfillService;
import com.hyperbrain.sync.application.SyncOutcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests of the initial Notion import (HU-14 CA-8): both databases are queried page by page
 * and persisted through the same upsert path as the webhooks, so re-running the backfill —
 * or overlapping it with webhook deliveries of the same pages (CA-28) — never duplicates.
 */
@IntegrationTest
@DisplayName("Notion backfill — initial import of Tasks and Cycles (HU-14 CA-8)")
class NotionBackfillIT {

    private static final String TASKS_DS = "1bf8bc9c5d918171b7ea000b7e326082";
    private static final String CYCLES_DS = "1bf8bc9c5d9181e78737000b45812f45";
    private static final String CYCLE_PAGE = "aaaa0000000000000000000000000001";
    private static final String TASK_PAGE_1 = "bbbb0000000000000000000000000001";
    private static final String TASK_PAGE_2 = "bbbb0000000000000000000000000002";

    private static final WireMockServer NOTION = new WireMockServer(
        WireMockConfiguration.options().dynamicPort());

    @DynamicPropertySource
    static void notionProperties(DynamicPropertyRegistry registry) {
        NOTION.start();
        registry.add("app.features.sync.notion-inbound.enabled", () -> "true");
        registry.add("app.features.sync.notion-outbound.enabled", () -> "true");
        registry.add("app.features.sync.notion-backfill-endpoint.enabled", () -> "true");
        registry.add("app.sync.notion.base-url", NOTION::baseUrl);
        registry.add("app.sync.notion.token", () -> "test-token");
        registry.add("app.sync.notion.tasks-data-source-id", () -> TASKS_DS);
        registry.add("app.sync.notion.cycles-data-source-id", () -> CYCLES_DS);
        registry.add("app.sync.notion.min-request-interval-ms", () -> "0");
        registry.add("app.sync.notion.backoff-base-ms", () -> "10");
        registry.add("app.sync.notion.max-attempts", () -> "2");
    }

    @AfterAll
    static void stopServer() {
        NOTION.stop();
    }

    @Autowired private NotionBackfillService backfillService;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanState() throws Exception {
        jdbcTemplate.update("DELETE FROM outbox_events");
        jdbcTemplate.update("DELETE FROM sync_mappings");
        jdbcTemplate.update("DELETE FROM processed_message");
        jdbcTemplate.update("DELETE FROM core_execution_profile");
        jdbcTemplate.update("DELETE FROM core_executable");
        jdbcTemplate.update("DELETE FROM core_cycle");
        try (var conn = jdbcTemplate.getDataSource().getConnection()) {
            DataFixture.insertSystemUser(conn);
        }
        NOTION.resetAll();
        stubQueries();
    }

    @Test
    @DisplayName("imports cycles first, then tasks with their relations resolved; pagination followed to the end")
    void imports_both_databases() {
        // When
        NotionBackfillService.BackfillSummary summary = backfillService.backfill();

        // Then
        assertThat(summary.cycles()).containsEntry(SyncOutcome.CREATED, 1);
        assertThat(summary.tasks()).containsEntry(SyncOutcome.CREATED, 2);

        Map<String, Object> task = jdbcTemplate.queryForMap("""
            SELECT e.name, c.name AS cycle_name
            FROM core_executable e
            LEFT JOIN core_cycle c ON c.id = e.cycle_id
            JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, TASK_PAGE_1);
        assertThat(task.get("name")).isEqualTo("Backfilled task");
        assertThat(task.get("cycle_name")).isEqualTo("Sprint 2");

        // The second task arrived through the paginated second query page
        Integer mappings = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM sync_mappings WHERE external_system = 'NOTION'", Integer.class);
        assertThat(mappings).isEqualTo(3);
    }

    @Test
    @DisplayName("CA-8/CA-28: re-running the backfill converges — once the score settles, unchanged pages are echoes")
    void rerun_is_idempotent() {
        // Given a completed first run. CREATE persists the row after the domain rules, so the
        // Prioritizer scores each task lazily on the FIRST re-ingest (#66a): that one re-run turns
        // null scores into their computed values (a real change, not an echo). From then on the score
        // is stable and the backfill is a pure echo.
        backfillService.backfill();
        backfillService.backfill(); // settles the lazily-computed scores
        Integer outboxAfterSettle = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events", Integer.class);

        // When re-running against the now-stable state
        NotionBackfillService.BackfillSummary settled = backfillService.backfill();

        // Then nothing is created or updated: equal last_edited_time passes CA-29 and the checksum
        // (now including the settled score) discards the echo (CA-4)
        assertThat(settled.cycles()).containsEntry(SyncOutcome.SKIPPED_ECHO, 1);
        assertThat(settled.tasks()).containsEntry(SyncOutcome.SKIPPED_ECHO, 2);
        Integer executables = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM core_executable", Integer.class);
        assertThat(executables).isEqualTo(2);
        Integer outboxAfterSettled = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events", Integer.class);
        assertThat(outboxAfterSettled).isEqualTo(outboxAfterSettle);
    }

    @Test
    @DisplayName("inbound-only properties are mirrored, and clearing them in Notion clears them even on an echo")
    void mirrors_inbound_only_properties() {
        // Given pages carrying the tracking properties
        stubPages(
            withProperties(cyclePage(), """
                "Description":{"type":"rich_text","rich_text":[{"plain_text":"Why it matters"}]},
                "Métrica":{"type":"rich_text","rich_text":[{"plain_text":"3 sessions a week"}]},"""),
            withProperties(taskPage(TASK_PAGE_1, "Tracked task", null), """
                "Bloqueado":{"type":"checkbox","checkbox":true},
                "Conservar":{"type":"checkbox","checkbox":true},
                "Terminado":{"type":"date","date":{"start":"2026-07-06"}},
                "Ticket ID":{"type":"rich_text","rich_text":[{"plain_text":"ABC-12"}]},
                "Effort":{"type":"number","number":45},"""));

        // When
        backfillService.backfill();

        // Then
        assertThat(jdbcTemplate.queryForMap("SELECT description, metric FROM core_cycle"))
            .containsEntry("description", "Why it matters")
            .containsEntry("metric", "3 sessions a week");
        Map<String, Object> task = jdbcTemplate.queryForMap("""
            SELECT e.is_blocked, e.keep, e.finished_on::text AS finished_on, e.ticket_ref, p.estimated_minutes
            FROM core_executable e JOIN core_execution_profile p ON p.executable_id = e.id
            """);
        assertThat(task)
            .containsEntry("is_blocked", true)
            .containsEntry("keep", true)
            .containsEntry("finished_on", "2026-07-06")
            .containsEntry("ticket_ref", "ABC-12")
            .containsEntry("estimated_minutes", 45);

        // When they are emptied in Notion
        stubPages(
            withProperties(cyclePage(), """
                "Description":{"type":"rich_text","rich_text":[]},
                "Métrica":{"type":"rich_text","rich_text":[]},"""),
            withProperties(taskPage(TASK_PAGE_1, "Tracked task", null), """
                "Bloqueado":{"type":"checkbox","checkbox":false},
                "Conservar":{"type":"checkbox","checkbox":false},
                "Terminado":{"type":"date","date":null},
                "Ticket ID":{"type":"rich_text","rich_text":[]},"""));
        backfillService.backfill();

        // Then
        assertThat(jdbcTemplate.queryForMap("SELECT description, metric FROM core_cycle"))
            .containsEntry("description", null)
            .containsEntry("metric", null);
        assertThat(jdbcTemplate.queryForMap(
            "SELECT is_blocked, keep, finished_on, ticket_ref FROM core_executable"))
            .containsEntry("is_blocked", false)
            .containsEntry("keep", false)
            .containsEntry("finished_on", null)
            .containsEntry("ticket_ref", null);
    }

    private static String withProperties(String page, String properties) {
        return page.replace("\"properties\":{", "\"properties\":{" + properties);
    }

    private void stubPages(String cycle, String task) {
        NOTION.resetAll();
        stubQuery(CYCLES_DS, cycle);
        stubQuery(TASKS_DS, task);
    }

    private void stubQuery(String dataSource, String page) {
        NOTION.stubFor(post(urlEqualTo("/v1/data_sources/" + dataSource + "/query"))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {"object":"list","results":[%s],"has_more":false,"next_cursor":null}
                    """.formatted(page))));
    }

    private void stubQueries() {
        // Cycles: single page of results
        NOTION.stubFor(post(urlEqualTo("/v1/data_sources/" + CYCLES_DS + "/query"))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {"object":"list","results":[%s],"has_more":false,"next_cursor":null}
                    """.formatted(cyclePage()))));
        // Tasks: two pages to exercise pagination
        NOTION.stubFor(post(urlEqualTo("/v1/data_sources/" + TASKS_DS + "/query"))
            .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.notMatching(".*start_cursor.*"))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {"object":"list","results":[%s],"has_more":true,"next_cursor":"cursor-2"}
                    """.formatted(taskPage(TASK_PAGE_1, "Backfilled task", CYCLE_PAGE)))));
        NOTION.stubFor(post(urlEqualTo("/v1/data_sources/" + TASKS_DS + "/query"))
            .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath(
                "$.start_cursor", com.github.tomakehurst.wiremock.client.WireMock.equalTo("cursor-2")))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                    {"object":"list","results":[%s],"has_more":false,"next_cursor":null}
                    """.formatted(taskPage(TASK_PAGE_2, "Second page task", null)))));
    }

    private static String cyclePage() {
        return """
            {"object":"page","id":"%s","last_edited_time":"2026-07-07T14:00:00.000Z",
             "archived":false,"in_trash":false,
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"Sprint 2"}]},
               "Type":{"type":"select","select":{"name":"MCI"}},
               "Date":{"type":"date","date":{"start":"2026-07-01","end":"2026-07-14"}},
               "Inactive":{"type":"checkbox","checkbox":false}}}
            """.formatted(CYCLE_PAGE);
    }

    private static String taskPage(String pageId, String name, String cyclePageId) {
        String cycleRelation = cyclePageId != null
            ? ",\"Cycle\":{\"type\":\"relation\",\"relation\":[{\"id\":\"" + cyclePageId + "\"}]}"
            : "";
        return """
            {"object":"page","id":"%s","last_edited_time":"2026-07-07T15:00:00.000Z",
             "archived":false,"in_trash":false,
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"%s"}]},
               "Status":{"type":"status","status":{"name":"Not started"}},
               "Complete":{"type":"checkbox","checkbox":false},
               "Type":{"type":"select","select":{"name":"Task"}}%s}}
            """.formatted(pageId, name, cycleRelation);
    }
}
