package com.hyperbrain.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.hyperbrain.shared.outbox.OutboxWorker;
import com.hyperbrain.support.DataFixture;
import com.hyperbrain.support.IntegrationTest;
import com.hyperbrain.sync.infrastructure.NotionSyncProperties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end pipeline tests for the Notion write-back (HU-10, CA-11): a {@code core_executable}
 * or {@code core_cycle} change drained from the outbox must produce the right REST calls against
 * a stubbed Notion API (WireMock) and close the {@code sync_mappings} synchronously (ADR-011 —
 * no result queue), while {@code source_system=NOTION} changes never call the API.
 */
@IntegrationTest
@DisplayName("Notion write-back — outbound sync pipeline (HU-10)")
class NotionWriteBackIT {

    private static final String TASKS_DS = "tasksds0000000000000000000000001";
    private static final String CYCLES_DS = "cyclesds000000000000000000000001";

    private static final WireMockServer NOTION = new WireMockServer(
        WireMockConfiguration.options().dynamicPort());

    @DynamicPropertySource
    static void notionProperties(DynamicPropertyRegistry registry) {
        NOTION.start();
        registry.add("app.features.sync.notion-inbound.enabled", () -> "true");
        registry.add("app.features.sync.notion-outbound.enabled", () -> "true");
        registry.add("app.features.sync.notion-recreate-missing.enabled", () -> "true");
        registry.add("app.sync.notion.base-url", NOTION::baseUrl);
        registry.add("app.sync.notion.token", () -> "test-token");
        registry.add("app.sync.notion.tasks-data-source-id", () -> TASKS_DS);
        registry.add("app.sync.notion.cycles-data-source-id", () -> CYCLES_DS);
        // Keep retries fast and deterministic in tests.
        registry.add("app.sync.notion.min-request-interval-ms", () -> "0");
        registry.add("app.sync.notion.backoff-base-ms", () -> "10");
        registry.add("app.sync.notion.max-attempts", () -> "3");
    }

    @AfterAll
    static void stopServer() {
        NOTION.stop();
    }

    private static final String BOT_USER_ID = "b0700000-0000-0000-0000-0000000000b0";
    private static final String PERSON_USER_ID = "9e9e0000-0000-0000-0000-0000000000e9";

    @Autowired private OutboxWorker outboxWorker;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private NotionSyncProperties notionProperties;

    @BeforeEach
    void cleanState() throws Exception {
        jdbcTemplate.update("DELETE FROM outbox_events");
        jdbcTemplate.update("DELETE FROM sync_write_commands");
        jdbcTemplate.update("DELETE FROM sync_mappings");
        jdbcTemplate.update("DELETE FROM core_execution_profile");
        jdbcTemplate.update("DELETE FROM core_executable");
        jdbcTemplate.update("DELETE FROM core_cycle");
        try (var conn = jdbcTemplate.getDataSource().getConnection()) {
            DataFixture.insertSystemUser(conn);
        }
        // The outbound staleness guard is inert unless the integration bot id is configured; each
        // test opts in explicitly, so reset it to keep the existing full-mirror tests unaffected.
        notionProperties.setBotUserId("");
        NOTION.resetAll();
    }

    @Test
    @DisplayName("CREATE: posts the full attribute mapping and persists the page_id in sync_mappings (CA-3)")
    void create_posts_page_and_persists_mapping() throws Exception {
        // Given an unmapped executable with every mapped attribute populated
        UUID localId = insertExecutable("TASK", "TODO");
        insertProfile(localId, 5, 1, 4);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableCreatedEvent", "SYSTEM");
        String pageId = "2fa8bc9c-5d91-81ba-b3c9-f2a27fa48cc9";
        stubCreatePage(TASKS_DS, pageId);

        // When the outbox drains
        outboxWorker.drainBatch();

        // Then the POST carries the attribute-by-attribute mapping of issue #15
        LoggedRequest request = singleRequest(
            postRequestedFor(urlEqualTo("/v1/pages"))
                .withHeader("Authorization", WireMock.equalTo("Bearer test-token"))
                .withHeader("Notion-Version", WireMock.equalTo("2025-09-03")));
        JsonNode body = objectMapper.readTree(request.getBodyAsString());
        assertThat(body.path("parent").path("data_source_id").asText()).isEqualTo(TASKS_DS);
        JsonNode props = body.path("properties");
        assertThat(props.path("Name").path("title").get(0).path("text").path("content").asText())
            .isEqualTo("Write tests");
        assertThat(props.path("Description").path("rich_text").get(0).path("text").path("content").asText())
            .isEqualTo("Detailed description");
        assertThat(props.path("Status").path("status").path("name").asText()).isEqualTo("Not started");
        assertThat(props.path("Complete").path("checkbox").asBoolean()).isFalse();
        assertThat(props.path("Type").path("select").path("name").asText()).isEqualTo("Task");
        assertThat(props.path("Priority Score").path("number").asDouble()).isEqualTo(0.8);
        assertThat(props.path("Urgence").path("number").asDouble()).isEqualTo(0.6);
        assertThat(props.has("Effort")).isFalse(); // minutes, owned by Notion
        assertThat(props.path("Energy").path("select").path("name").asText()).isEqualTo("Intense");
        assertThat(props.path("Mental Load").path("select").path("name").asText()).isEqualTo("Routine");
        assertThat(props.path("Impact").path("select").path("name").asText()).isEqualTo("High");
        assertThat(props.path("Date").path("date").path("start").asText()).isNotBlank();

        // And the sync_mapping closes synchronously with the normalized page_id (no result queue)
        Map<String, Object> mapping = jdbcTemplate.queryForMap(
            "SELECT external_id, last_known_checksum, sync_status, last_synced_at "
                + "FROM sync_mappings WHERE external_system = 'NOTION' AND local_id = ?", localId);
        assertThat(mapping.get("external_id")).isEqualTo("2fa8bc9c5d9181bab3c9f2a27fa48cc9");
        assertThat((String) mapping.get("last_known_checksum")).hasSize(64);
        assertThat(mapping.get("sync_status")).isEqualTo("SYNCED");
        assertThat(mapping.get("last_synced_at")).isNotNull();
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("UPDATE: patches the mapped page and refreshes checksum + last_synced_at (CA-4, CA-7)")
    void update_patches_mapped_page() {
        // Given a mapped executable
        UUID localId = insertExecutable("ACTIVITY", "IN_PROGRESS");
        String externalId = "page00000000000000000000000000aa";
        insertMapping(localId, externalId, "previous-checksum");
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableUpdatedEvent", "APPLE");
        stubPatchPage(externalId);

        // When
        outboxWorker.drainBatch();

        // Then only the mapped page is patched with the affected properties
        singleRequest(patchRequestedFor(urlEqualTo("/v1/pages/" + externalId))
            .withRequestBody(matchingJsonPath("$.properties.Status.status.name",
                WireMock.equalTo("In progress"))));
        String checksum = jdbcTemplate.queryForObject(
            "SELECT last_known_checksum FROM sync_mappings WHERE external_id = ?",
            String.class, externalId);
        assertThat(checksum).hasSize(64).isNotEqualTo("previous-checksum");
    }

    @Test
    @DisplayName("closure: TaskCompletedEvent writes Status=Done and Complete=true")
    void completion_marks_done_and_complete() {
        // Given a mapped executable completed in iOS
        UUID localId = insertExecutable("TASK", "DONE");
        String externalId = "page00000000000000000000000000bb";
        insertMapping(localId, externalId, null);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "TaskCompletedEvent", "APPLE");
        stubPatchPage(externalId);

        // When
        outboxWorker.drainBatch();

        // Then
        singleRequest(patchRequestedFor(urlEqualTo("/v1/pages/" + externalId))
            .withRequestBody(matchingJsonPath("$.properties.Status.status.name",
                WireMock.equalTo("Done")))
            .withRequestBody(matchingJsonPath("$.properties.Complete.checkbox",
                WireMock.equalTo("true"))));
    }

    @Test
    @DisplayName("DELETE: archives the page and removes the sync_mapping (CA-5)")
    void delete_archives_page_and_removes_mapping() {
        // Given a mapping whose executable was already deleted locally
        UUID localId = UUID.randomUUID();
        String externalId = "page00000000000000000000000000cc";
        insertMapping(localId, externalId, null);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableDeletedEvent", "SYSTEM");
        stubPatchPage(externalId);

        // When
        outboxWorker.drainBatch();

        // Then
        singleRequest(patchRequestedFor(urlEqualTo("/v1/pages/" + externalId))
            .withRequestBody(matchingJsonPath("$.archived", WireMock.equalTo("true"))));
        Integer mappings = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM sync_mappings WHERE external_id = ?", Integer.class, externalId);
        assertThat(mappings).isZero();
    }

    @Test
    @DisplayName("DELETE: Notion 400 validation_error already-archived is treated as success and cleans the mapping")
    void delete_already_archived_page_is_idempotent() {
        // Given a page that was already archived in Notion before the outbox event fires
        UUID localId = UUID.randomUUID();
        String externalId = "page0000000000000000000000000dd2";
        insertMapping(localId, externalId, null);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableDeletedEvent", "SYSTEM");
        NOTION.stubFor(WireMock.patch(urlEqualTo("/v1/pages/" + externalId))
            .willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"object\":\"error\",\"status\":400,\"code\":\"validation_error\"," +
                    "\"message\":\"Can't edit block that is archived. You must unarchive the block before editing.\"}")));

        // When
        outboxWorker.drainBatch();

        // Then the event completes and the stale mapping is removed
        assertThat(unprocessedEvents()).isZero();
        Integer mappings = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM sync_mappings WHERE external_id = ?", Integer.class, externalId);
        assertThat(mappings).isZero();
    }

    @Test
    @DisplayName("Cycles: a task with an unmapped cycle creates the cycle page first and links the relation (CA-6)")
    void unmapped_cycle_is_created_before_the_task() throws Exception {
        // Given an executable owned by a cycle that has no Notion page yet
        UUID cycleId = insertCycle("Sprint 2", "MCI", "ACTIVE");
        UUID localId = insertExecutable("TASK", "TODO", cycleId);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableCreatedEvent", "SYSTEM");
        String cyclePageId = "3f000000-0000-0000-0000-00000000cccc".replace("-", "");
        stubCreatePage(CYCLES_DS, cyclePageId);
        stubCreatePage(TASKS_DS, "4f000000000000000000000000000000");

        // When
        outboxWorker.drainBatch();

        // Then the cycle page carries the core_cycle mapping (Name/Type/Date/Inactive)
        LoggedRequest cycleRequest = singleRequest(postRequestedFor(urlEqualTo("/v1/pages"))
            .withRequestBody(matchingJsonPath("$.parent.data_source_id",
                WireMock.equalTo(CYCLES_DS))));
        JsonNode cycleProps = objectMapper.readTree(cycleRequest.getBodyAsString()).path("properties");
        assertThat(cycleProps.path("Name").path("title").get(0).path("text").path("content").asText())
            .isEqualTo("Sprint 2");
        assertThat(cycleProps.path("Type").path("select").path("name").asText()).isEqualTo("MCI");
        assertThat(cycleProps.path("Inactive").path("checkbox").asBoolean()).isFalse();

        // And the task page links the Cycle relation to the fresh cycle page
        LoggedRequest taskRequest = singleRequest(postRequestedFor(urlEqualTo("/v1/pages"))
            .withRequestBody(matchingJsonPath("$.parent.data_source_id",
                WireMock.equalTo(TASKS_DS))));
        JsonNode taskProps = objectMapper.readTree(taskRequest.getBodyAsString()).path("properties");
        assertThat(taskProps.path("Cycle").path("relation").get(0).path("id").asText())
            .isEqualTo(cyclePageId);

        // And both entities closed their mappings
        Integer mappings = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM sync_mappings WHERE external_system = 'NOTION'", Integer.class);
        assertThat(mappings).isEqualTo(2);
    }

    @Test
    @DisplayName("inbound Apple reminder (SYNC_APPLE aggregate) propagates to Notion with title/notes/date (CA-2)")
    void inbound_apple_reminder_propagates_to_notion() throws Exception {
        // Given an executable ingested by the HU-09 reminder handler and its inbound-shaped event
        UUID localId = insertExecutable("TASK", "TODO");
        String entityId = "EKReminder-" + UUID.randomUUID();
        jdbcTemplate.update("""
            INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, source_system, occurred_at)
            VALUES (?, 'SYNC_APPLE', ?, 'ReminderSyncedEvent', ?::jsonb, 'APPLE', now())
            """, UUID.randomUUID(), entityId,
            "{\"local_id\":\"" + localId + "\",\"entity_id\":\"" + entityId + "\",\"operation\":\"CREATED\"}");
        stubCreatePage(TASKS_DS, "7f000000000000000000000000000000");

        // When
        outboxWorker.drainBatch();

        // Then the page carries the reminder attributes and the mapping closes on the local id
        LoggedRequest request = singleRequest(postRequestedFor(urlEqualTo("/v1/pages")));
        JsonNode props = objectMapper.readTree(request.getBodyAsString()).path("properties");
        assertThat(props.path("Name").path("title").get(0).path("text").path("content").asText())
            .isEqualTo("Write tests");
        assertThat(props.path("Description").path("rich_text").get(0).path("text").path("content").asText())
            .isEqualTo("Detailed description");
        assertThat(props.path("Type").path("select").path("name").asText()).isEqualTo("Task");
        assertThat(props.path("Complete").path("checkbox").asBoolean()).isFalse();
        UUID mappedLocal = jdbcTemplate.queryForObject(
            "SELECT local_id FROM sync_mappings WHERE external_system = 'NOTION'", UUID.class);
        assertThat(mappedLocal).isEqualTo(localId);
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("an episode born DONE creates its page: «Siesta», closed, under its cycle, with its hours")
    void an_episode_recorded_after_the_fact_creates_its_notion_page() throws Exception {
        // The nap NapActivityRecorder writes: an ACTIVITY born DONE, filed under the user's «Sueño»
        // cycle, over the window it really happened in. It has no Notion page yet and the event is a
        // genuine create (ExecutableCreatedEvent, never the update-only reflection route), so the
        // page must be created rather than skipped.
        UUID sleepCycle = insertCycle("Sueño", "PHASE", "ACTIVE");
        UUID nap = insertRecordedNap(sleepCycle);
        insertOutboxEvent(nap, "CORE_EXECUTABLE", "ExecutableCreatedEvent", "SYSTEM");
        stubCreatePage(CYCLES_DS, "8f000000000000000000000000000001");
        String pageId = "8f000000000000000000000000000002";
        stubCreatePage(TASKS_DS, pageId);

        // When
        outboxWorker.drainBatch();

        // Then the Tasks page carries the episode as what it was: sleep, already over.
        LoggedRequest request = singleRequest(postRequestedFor(urlEqualTo("/v1/pages"))
            .withRequestBody(matchingJsonPath("$.parent.data_source_id",
                WireMock.equalTo(TASKS_DS))));
        JsonNode props = objectMapper.readTree(request.getBodyAsString()).path("properties");
        assertThat(props.path("Name").path("title").get(0).path("text").path("content").asText())
            .isEqualTo("Siesta");
        assertThat(props.path("Type").path("select").path("name").asText()).isEqualTo("Activity");
        // Born DONE: Status and the derived Complete checkbox must both read closed on the very first
        // write, not on a later reflection — there is no later state for this row to move to.
        assertThat(props.path("Status").path("status").path("name").asText()).isEqualTo("Done");
        assertThat(props.path("Complete").path("checkbox").asBoolean()).isTrue();
        // Its real window travels as a range, which is what makes it readable as an episode at all.
        assertThat(props.path("Date").path("date").path("start").asText()).isNotBlank();
        assertThat(props.path("Date").path("date").path("end").asText()).isNotBlank();
        // And the relation lands, so the nap shows up under the commitment it belongs to.
        assertThat(props.path("Cycle").path("relation").get(0).path("id").asText())
            .isEqualTo("8f000000000000000000000000000001");

        // And the mapping closes, so the next re-timing of the same nap patches this page instead of
        // creating a second one.
        Integer mappings = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM sync_mappings WHERE external_system = 'NOTION' AND local_id = ?",
            Integer.class, nap);
        assertThat(mappings).isEqualTo(1);
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("loop protection: source_system=NOTION never calls the Notion API (CA-2, CA-11)")
    void notion_sourced_change_is_not_written_back() {
        // Given a Notion-originated change
        UUID localId = insertExecutable("TASK", "TODO");
        insertMapping(localId, "page00000000000000000000000000dd", null);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableUpdatedEvent", "NOTION");

        // When
        outboxWorker.drainBatch();

        // Then no HTTP call reaches the stub and the event completes normally
        assertThat(NOTION.getAllServeEvents()).isEmpty();
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("#66a IT-d: a SYSTEM score reflection on an unmapped executable creates no Notion page (regression 9921c80)")
    void system_reflection_on_unmapped_executable_creates_no_page() {
        // Given an executable with no Notion sync_mapping (e.g. an ACTIVITY that only lives in Apple)
        // and a SYSTEM score reflection event — the update-only path must not fabricate a page.
        UUID localId = insertExecutable("TASK", "TODO");
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM");
        stubCreatePage(TASKS_DS, "7f000000000000000000000000000000");

        // When the outbox drains
        outboxWorker.drainBatch();

        // Then createPage was never invoked and no mapping was fabricated; the event still completes
        assertThat(NOTION.findAll(postRequestedFor(urlPathEqualTo("/v1/pages")))).isEmpty();
        Integer mappings = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM sync_mappings WHERE local_id = ?", Integer.class, localId);
        assertThat(mappings).isZero();
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("AGENDA entities do propagate to Notion (ADR-009 applies only to Apple)")
    void agenda_propagates_to_notion() {
        // Given an AGENDA executable (read-only towards Apple, visible in Notion)
        UUID localId = insertExecutable("AGENDA", "TODO");
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableCreatedEvent", "APPLE");
        stubCreatePage(TASKS_DS, "5f000000000000000000000000000000");

        // When
        outboxWorker.drainBatch();

        // Then
        singleRequest(postRequestedFor(urlEqualTo("/v1/pages"))
            .withRequestBody(matchingJsonPath("$.properties.Type.select.name",
                WireMock.equalTo("Agenda"))));
    }

    @Test
    @DisplayName("page deleted manually in Notion: 404 on UPDATE repairs the mapping (CA-15)")
    void manual_deletion_in_notion_repairs_mapping() {
        // Given a mapping pointing at a page that no longer exists
        UUID localId = insertExecutable("TASK", "TODO");
        String staleId = "page00000000000000000000000000ee";
        insertMapping(localId, staleId, null);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM");
        NOTION.stubFor(WireMock.patch(urlEqualTo("/v1/pages/" + staleId))
            .willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"object\":\"error\",\"status\":404,\"code\":\"object_not_found\"}")));
        stubCreatePage(TASKS_DS, "6f000000000000000000000000000000");

        // When
        outboxWorker.drainBatch();

        // Then the stale mapping is replaced by one pointing at the recreated page
        List<String> externalIds = jdbcTemplate.queryForList(
            "SELECT external_id FROM sync_mappings WHERE local_id = ?", String.class, localId);
        assertThat(externalIds).containsExactly("6f000000000000000000000000000000");
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("rate limit: a 429 with Retry-After is retried and succeeds (CA-8)")
    void rate_limited_call_is_retried() {
        // Given the stub rejects the first PATCH with 429 and accepts the second
        UUID localId = insertExecutable("TASK", "TODO");
        String externalId = "page00000000000000000000000000ff";
        insertMapping(localId, externalId, null);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM");
        NOTION.stubFor(WireMock.patch(urlEqualTo("/v1/pages/" + externalId))
            .inScenario("rate-limit").whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "0"))
            .willSetStateTo("recovered"));
        NOTION.stubFor(WireMock.patch(urlEqualTo("/v1/pages/" + externalId))
            .inScenario("rate-limit").whenScenarioStateIs("recovered")
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{}")));

        // When
        outboxWorker.drainBatch();

        // Then the write eventually lands and the event completes
        NOTION.verify(2, patchRequestedFor(urlEqualTo("/v1/pages/" + externalId)));
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("Notion unavailable: persistent 5xx leaves the event unprocessed and marks the mapping ERROR (CA-13)")
    void persistent_server_error_leaves_event_for_retry() {
        // Given the Notion API answers 503 to everything
        UUID localId = insertExecutable("TASK", "TODO");
        String externalId = "page000000000000000000000000abcd";
        insertMapping(localId, externalId, null);
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "ExecutableUpdatedEvent", "SYSTEM");
        NOTION.stubFor(WireMock.patch(urlEqualTo("/v1/pages/" + externalId))
            .willReturn(aResponse().withStatus(503)));

        // When
        outboxWorker.drainBatch();

        // Then all attempts were exhausted, the event stays queued and the failure is visible
        NOTION.verify(3, patchRequestedFor(urlEqualTo("/v1/pages/" + externalId)));
        assertThat(unprocessedEvents()).isEqualTo(1);
        String status = jdbcTemplate.queryForObject(
            "SELECT sync_status FROM sync_mappings WHERE external_id = ?", String.class, externalId);
        assertThat(status).isEqualTo("ERROR");
    }

    // ── ADR-020: score reflections are field-scoped and skip the pre-read ─────

    @Test
    @DisplayName("burst: a SYSTEM score reflection PATCHes only the scores and never pre-reads the page")
    void score_reflection_is_field_scoped_and_skips_preread() throws Exception {
        // Given a mapped executable whose page the user could be editing, and a SYSTEM score
        // reflection. The bot id is configured, yet a reflection must still skip the guard.
        notionProperties.setBotUserId(BOT_USER_ID);
        UUID localId = insertExecutable("TASK", "IN_PROGRESS");
        String externalId = "page0000000000000000000000ref001";
        insertMapping(localId, externalId, "previous-checksum");
        insertReflectionEvent(localId);
        stubPatchPage(externalId);

        // When the outbox drains
        outboxWorker.drainBatch();

        // Then only the two SYSTEM-owned score properties are patched — the user's Name/Status edit
        // in flight is physically never overwritten
        LoggedRequest patch = singleRequest(patchRequestedFor(urlEqualTo("/v1/pages/" + externalId)));
        JsonNode props = objectMapper.readTree(patch.getBodyAsString()).path("properties");
        assertThat(props.size()).isEqualTo(2);
        assertThat(props.has("Priority Score")).isTrue();
        assertThat(props.has("Urgence")).isTrue();
        assertThat(props.has("Name")).isFalse();
        assertThat(props.has("Status")).isFalse();
        // And no pre-read (GET) is issued for the reflection
        assertThat(NOTION.findAll(getRequestedFor(urlEqualTo("/v1/pages/" + externalId)))).isEmpty();
        // And the checksum still refreshes over the full mirror so the inbound echo is recognized
        String checksum = jdbcTemplate.queryForObject(
            "SELECT last_known_checksum FROM sync_mappings WHERE external_id = ?",
            String.class, externalId);
        assertThat(checksum).hasSize(64).isNotEqualTo("previous-checksum");
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("guard: a full-mirror write-back is discarded when a person is editing the page in flight")
    void full_mirror_discarded_when_person_editing() {
        // Given a mapped executable and an Apple domain change to write back, but the page's last
        // editor is a person whose edit is newer than our last sync (a burst in flight)
        notionProperties.setBotUserId(BOT_USER_ID);
        UUID localId = insertExecutable("TASK", "DONE");
        String externalId = "page0000000000000000000000grd001";
        insertMapping(localId, externalId, "previous-checksum");
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "TaskCompletedEvent", "APPLE");
        stubRetrievePage(externalId, PERSON_USER_ID, OffsetDateTime.now().plusMinutes(5));
        stubPatchPage(externalId);

        // When
        outboxWorker.drainBatch();

        // Then the write-back is discarded: no PATCH, the mapping keeps its checksum, event completes
        assertThat(NOTION.findAll(patchRequestedFor(urlEqualTo("/v1/pages/" + externalId)))).isEmpty();
        String checksum = jdbcTemplate.queryForObject(
            "SELECT last_known_checksum FROM sync_mappings WHERE external_id = ?",
            String.class, externalId);
        assertThat(checksum).isEqualTo("previous-checksum");
        assertThat(unprocessedEvents()).isZero();
    }

    @Test
    @DisplayName("guard: a full-mirror write-back proceeds when the page's last editor is the bot")
    void full_mirror_proceeds_when_last_editor_is_bot() {
        // Given the page's last edit was the Core's own write (last_edited_by = the integration bot)
        notionProperties.setBotUserId(BOT_USER_ID);
        UUID localId = insertExecutable("TASK", "DONE");
        String externalId = "page0000000000000000000000grd002";
        insertMapping(localId, externalId, "previous-checksum");
        insertOutboxEvent(localId, "CORE_EXECUTABLE", "TaskCompletedEvent", "APPLE");
        stubRetrievePage(externalId, BOT_USER_ID, OffsetDateTime.now().plusMinutes(5));
        stubPatchPage(externalId);

        // When
        outboxWorker.drainBatch();

        // Then the Core's own prior write does not block the follow-up: the full mirror is written
        singleRequest(patchRequestedFor(urlEqualTo("/v1/pages/" + externalId))
            .withRequestBody(matchingJsonPath("$.properties.Status.status.name",
                WireMock.equalTo("Done"))));
        String checksum = jdbcTemplate.queryForObject(
            "SELECT last_known_checksum FROM sync_mappings WHERE external_id = ?",
            String.class, externalId);
        assertThat(checksum).hasSize(64).isNotEqualTo("previous-checksum");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void stubCreatePage(String dataSourceId, String pageId) {
        NOTION.stubFor(post(urlPathEqualTo("/v1/pages"))
            .withRequestBody(matchingJsonPath("$.parent.data_source_id",
                WireMock.equalTo(dataSourceId)))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"object\":\"page\",\"id\":\"" + pageId + "\"}")));
    }

    private void stubPatchPage(String pageId) {
        NOTION.stubFor(WireMock.patch(urlEqualTo("/v1/pages/" + pageId))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"object\":\"page\",\"id\":\"" + pageId + "\"}")));
    }

    private void stubRetrievePage(String pageId, String lastEditedById, OffsetDateTime lastEditedTime) {
        NOTION.stubFor(get(urlEqualTo("/v1/pages/" + pageId))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"object\":\"page\",\"id\":\"" + pageId + "\","
                    + "\"last_edited_by\":{\"object\":\"user\",\"id\":\"" + lastEditedById + "\"},"
                    + "\"last_edited_time\":\"" + lastEditedTime + "\"}")));
    }

    private LoggedRequest singleRequest(
        com.github.tomakehurst.wiremock.matching.RequestPatternBuilder pattern) {
        List<LoggedRequest> requests = NOTION.findAll(pattern);
        assertThat(requests).hasSize(1);
        return requests.get(0);
    }

    private UUID insertExecutable(String type, String status) {
        return insertExecutable(type, status, null);
    }

    private UUID insertExecutable(String type, String status, UUID cycleId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
            INSERT INTO core_executable
                (id, user_id, cycle_id, name, description, type, status,
                 priority_score, urgency_score, effort_score, start_time, end_time)
            VALUES (?, ?, ?, 'Write tests', 'Detailed description', ?, ?,
                    0.8, 0.6, 2.5, now(), now() + interval '1 hour')
            """, id, DataFixture.SYSTEM_USER_ID, cycleId, type, status);
        return id;
    }

    private void insertProfile(UUID executableId, int energyDrain, int mentalLoad, int impact) {
        jdbcTemplate.update("""
            INSERT INTO core_execution_profile (executable_id, energy_drain, mental_load, impact)
            VALUES (?, ?, ?, ?)
            """, executableId, energyDrain, mentalLoad, impact);
    }

    /**
     * An episode the system observed after the fact and recorded as done — the shape
     * {@code NapActivityRecorder} inserts: an {@code ACTIVITY} born {@code DONE}, authored by the
     * planner, over the real window it happened in, and explicitly not internal accounting.
     */
    private UUID insertRecordedNap(UUID cycleId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
            INSERT INTO core_executable
                (id, user_id, cycle_id, name, type, status, origin, start_time, end_time,
                 system_generated)
            VALUES (?, ?, ?, 'Siesta', 'ACTIVITY', 'DONE', 'PLANNER',
                    TIMESTAMPTZ '2026-07-10T14:00:00Z', TIMESTAMPTZ '2026-07-10T15:00:00Z', false)
            """, id, DataFixture.SYSTEM_USER_ID, cycleId);
        return id;
    }

    private UUID insertCycle(String name, String type, String status) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
            INSERT INTO core_cycle (id, user_id, name, type, status, start_date, end_date)
            VALUES (?, ?, ?, ?, ?, DATE '2026-07-01', DATE '2026-07-14')
            """, id, DataFixture.SYSTEM_USER_ID, name, type, status);
        return id;
    }

    private void insertMapping(UUID localId, String externalId, String checksum) {
        jdbcTemplate.update("""
            INSERT INTO sync_mappings
                (id, user_id, local_id, external_system, external_id, last_known_checksum, sync_status, last_synced_at)
            VALUES (?, ?, ?, 'NOTION', ?, ?, 'SYNCED', now())
            """, UUID.randomUUID(), DataFixture.SYSTEM_USER_ID, localId, externalId, checksum);
    }

    private void insertOutboxEvent(UUID localId, String aggregateType, String eventType,
                                   String sourceSystem) {
        jdbcTemplate.update("""
            INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, source_system, occurred_at)
            VALUES (?, ?, ?, ?, '{}'::jsonb, ?, now())
            """, UUID.randomUUID(), aggregateType, localId.toString(), eventType, sourceSystem);
    }

    /** A SYSTEM {@code ExecutableUpdatedEvent} carrying the ADR-020 score-reflection marker. */
    private void insertReflectionEvent(UUID localId) {
        jdbcTemplate.update("""
            INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, source_system, occurred_at)
            VALUES (?, 'CORE_EXECUTABLE', ?, 'ExecutableUpdatedEvent',
                    '{"operation":"UPDATED","reflection":"PRIORITY_SCORE"}'::jsonb, 'SYSTEM', now())
            """, UUID.randomUUID(), localId.toString());
    }

    private int unprocessedEvents() {
        Integer count = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE processed = false", Integer.class);
        return count == null ? 0 : count;
    }
}
