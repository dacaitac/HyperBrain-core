package com.hyperbrain.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.hyperbrain.shared.features.FeatureFlags;
import com.hyperbrain.support.DataFixture;
import com.hyperbrain.support.IntegrationTest;
import com.hyperbrain.sync.application.NotionTaskSyncService;
import com.hyperbrain.sync.application.SyncEventIngestionService;
import com.hyperbrain.sync.application.SyncOutcome;
import com.hyperbrain.sync.domain.model.NotionTaskPage;
import com.hyperbrain.sync.infrastructure.NotionEnvelopeNormalizer;
import com.hyperbrain.sync.infrastructure.NotionPageParser;
import com.hyperbrain.sync.infrastructure.SqsConsumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * End-to-end tests of the Notion inbound sync (HU-14): real {@code NotionWebhookEnvelope}
 * bodies pushed through the consumer pipeline (normalization → dedup → routing → handlers)
 * against a real PostgreSQL and a stubbed Notion API (WireMock). Covers the issue scenarios
 * 1-6 plus the burst/out-of-order convergence of CA-31 and the echo discard of CA-20.
 *
 * <p>The consumer entry point is invoked directly instead of through the shared LocalStack
 * queue: cached contexts of other IT classes keep listeners alive on {@code sync-events.fifo}
 * and would steal (and mis-acknowledge) Notion envelopes, since those contexts run without
 * the Notion handlers. Direct invocation keeps the burst scenario deterministic while
 * preserving the exact FIFO semantics (in-order per {@code MessageGroupId} = page id, with
 * duplicates and cross-group reordering simulated explicitly).
 */
@IntegrationTest
@DisplayName("Notion inbound sync — webhook envelopes → PostgreSQL (HU-14)")
class NotionInboundSyncIT {

    private static final String TASKS_DB = "1bf8bc9c5d91812b8c97e5e6450858aa";
    private static final String CYCLES_DB = "1bf8bc9c5d9181d882cfe1f4aa38f295";
    private static final String TASKS_DS = "1bf8bc9c5d918171b7ea000b7e326082";
    private static final String CYCLES_DS = "1bf8bc9c5d9181e78737000b45812f45";

    private static final WireMockServer NOTION = new WireMockServer(
        WireMockConfiguration.options().dynamicPort());

    @DynamicPropertySource
    static void notionProperties(DynamicPropertyRegistry registry) {
        NOTION.start();
        registry.add("app.features.sync.notion-inbound.enabled", () -> "true");
        registry.add("app.features.sync.notion-outbound.enabled", () -> "true");
        registry.add("app.sync.notion.base-url", NOTION::baseUrl);
        registry.add("app.sync.notion.token", () -> "test-token");
        registry.add("app.sync.notion.tasks-data-source-id", () -> TASKS_DS);
        registry.add("app.sync.notion.cycles-data-source-id", () -> CYCLES_DS);
        registry.add("app.sync.notion.tasks-database-id", () -> TASKS_DB);
        registry.add("app.sync.notion.cycles-database-id", () -> CYCLES_DB);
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
    @Autowired private NotionTaskSyncService taskSyncService;
    @Autowired private NotionPageParser pageParser;

    private SqsConsumer consumer;

    @BeforeEach
    void cleanState() throws Exception {
        consumer = new SqsConsumer(objectMapper, ingestionService, normalizer, features);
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
    }

    @Test
    @DisplayName("scenario 1 — CREATE: an automation delivery creates core_executable + sync_mapping and stages the Apple write-back")
    void automation_create_persists_executable() {
        String pageId = newPageId();

        deliverAutomation(pageId, taskPage(pageId, "Plan sprint", "Not started", false, "Task",
            "2026-07-07T15:00:00.000Z", null));

        Map<String, Object> row = jdbcTemplate.queryForMap("""
            SELECT e.name, e.type, e.status, m.external_id, m.last_known_checksum, m.last_synced_at
            FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_system = 'NOTION' AND m.external_id = ?
            """, pageId);
        assertThat(row.get("name")).isEqualTo("Plan sprint");
        assertThat(row.get("type")).isEqualTo("TASK");
        assertThat(row.get("status")).isEqualTo("TODO");
        assertThat((String) row.get("last_known_checksum")).hasSize(64);

        // The outbox carries the CREATED event with source NOTION (Apple picks it up, HU-09c).
        Map<String, Object> notionEvent = jdbcTemplate.queryForMap(
            "SELECT event_type, source_system FROM outbox_events WHERE source_system = 'NOTION'");
        assertThat(notionEvent.get("event_type")).isEqualTo("ExecutableCreatedEvent");
        assertThat(notionEvent.get("source_system")).isEqualTo("NOTION");
        // The post-upsert recompute persists the row's first score (NULL -> 0 counts as a move), so a
        // single SYSTEM reflection is staged so the domain-owned score reaches Notion (#66a).
        Map<String, Object> systemEvent = jdbcTemplate.queryForMap(
            "SELECT event_type, source_system FROM outbox_events WHERE source_system = 'SYSTEM'");
        assertThat(systemEvent.get("event_type")).isEqualTo("ExecutableUpdatedEvent");
    }

    @Test
    @DisplayName("scenario 2 — UPDATE via subscription (thin delivery): the page is fetched from the API and updated")
    void subscription_update_fetches_page() {
        // Given an already-synced task
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Original", "Not started", false, "Task",
            "2026-07-07T15:00:00.000Z", null));

        // And the API returns a newer state for the thin delivery
        NOTION.stubFor(get(urlEqualTo("/v1/pages/" + pageId))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody(taskPage(pageId, "Renamed in Notion", "In progress", false, "Task",
                    "2026-07-07T15:05:00.000Z", null))));

        // When
        deliverSubscription(pageId, TASKS_DS);

        // Then
        assertThat(mappedName(pageId)).isEqualTo("Renamed in Notion");
        assertThat(countExecutables()).isEqualTo(1);
    }

    @Test
    @DisplayName("scenario 3 — completing in Notion (Complete checkbox) marks the executable DONE")
    void completion_marks_done() {
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Task", "In progress", false, "Task",
            "2026-07-07T15:00:00.000Z", null));

        // Complete wins over a stale Status (CA-5)
        deliverAutomation(pageId, taskPage(pageId, "Task", "In progress", true, "Task",
            "2026-07-07T15:01:00.000Z", null));

        String status = jdbcTemplate.queryForObject("""
            SELECT e.status FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, String.class, pageId);
        assertThat(status).isEqualTo("DONE");
    }

    @Test
    @DisplayName("bug #2 — an AGENDA completed via Status (checkbox off) lands DONE and stages the propagation")
    void agenda_status_done_without_checkbox_marks_done() {
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Doctor appointment", "Not started", false, "Agenda",
            "2026-07-07T15:00:00.000Z", null));
        jdbcTemplate.update("DELETE FROM outbox_events");

        // The user sets Status=Done in Notion but never ticks the Complete checkbox
        deliverAutomation(pageId, taskPage(pageId, "Doctor appointment", "Done", false, "Agenda",
            "2026-07-07T15:01:00.000Z", null));

        Map<String, Object> row = jdbcTemplate.queryForMap("""
            SELECT e.type, e.status FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, pageId);
        assertThat(row.get("type")).isEqualTo("AGENDA");
        assertThat(row.get("status")).isEqualTo("DONE");
        // The completing edit is a real domain change → one NOTION event staged for the Apple write-back
        Integer notionEvents = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE source_system = 'NOTION' AND aggregate_id = ?",
            Integer.class, localId(pageId).toString());
        assertThat(notionEvents).isEqualTo(1);
    }

    @Test
    @DisplayName("bug #1 — un-completing a DONE AGENDA via Status (In progress, checkbox off) re-opens it to IN_PROGRESS")
    void agenda_status_reopen_marks_in_progress() {
        String pageId = newPageId();
        // Given an AGENDA already DONE in the Core (completed via Status, checkbox off)
        deliverAutomation(pageId, taskPage(pageId, "Doctor appointment", "Done", false, "Agenda",
            "2026-07-07T15:00:00.000Z", null));
        assertThat(mappedStatus(pageId)).isEqualTo("DONE");
        jdbcTemplate.update("DELETE FROM outbox_events");

        // When the user moves Status back to In progress (checkbox still off): both signals non-completed
        deliverAutomation(pageId, taskPage(pageId, "Doctor appointment", "In progress", false, "Agenda",
            "2026-07-07T15:05:00.000Z", null));

        // Then the reopened task settles at IN_PROGRESS (Option B maps Status=In progress directly;
        // had the user left Not started it would drop to TODO and DR-02 would lift it) and propagates
        assertThat(mappedStatus(pageId)).isEqualTo("IN_PROGRESS");
        Integer notionEvents = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE source_system = 'NOTION' AND aggregate_id = ?",
            Integer.class, localId(pageId).toString());
        assertThat(notionEvents).isEqualTo(1);
    }

    @Test
    @DisplayName("completing a Task via the Complete checkbox then clearing it re-opens to IN_PROGRESS (reflected Status=Done notwithstanding)")
    void checkbox_complete_then_uncheck_reopens() {
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Task", "In progress", false, "Task",
            "2026-07-07T15:00:00.000Z", null));
        // The user ticks Complete → DONE; the on-ingestion canonical reflection then leaves
        // Status=Done on the page (that is the very bug fix under test on the outbound side)
        deliverAutomation(pageId, taskPage(pageId, "Task", "In progress", true, "Task",
            "2026-07-07T15:01:00.000Z", null));
        assertThat(mappedStatus(pageId)).isEqualTo("DONE");

        // When the user clears only the checkbox — Status still reads the reflected "Done"
        deliverAutomation(pageId, taskPage(pageId, "Task", "Done", false, "Task",
            "2026-07-07T15:02:00.000Z", null));

        // Then Complete is authoritative for the re-open: the item drops to TODO and DR-02 lifts it
        assertThat(mappedStatus(pageId)).isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("scenario 4 — DELETE: a trashed page removes the entity and its mapping (CA-7)")
    void trashed_page_deletes_entity() {
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Doomed", "Not started", false, "Task",
            "2026-07-07T15:00:00.000Z", null));
        assertThat(countMapped(pageId)).isEqualTo(1);

        deliverAutomation(pageId, trashedPage(pageId, "2026-07-07T15:02:00.000Z"));

        assertThat(countMapped(pageId)).isZero();
        assertThat(countExecutables()).isZero();
        Integer deletions = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE event_type = 'ExecutableDeletedEvent'",
            Integer.class);
        assertThat(deletions).isEqualTo(1);
    }

    @Test
    @DisplayName("subscription DELETE: a 404 on fetch is processed as DELETED")
    void vanished_page_on_fetch_deletes_entity() {
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Ghost", "Not started", false, "Task",
            "2026-07-07T15:00:00.000Z", null));
        NOTION.stubFor(get(urlEqualTo("/v1/pages/" + pageId))
            .willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"object\":\"error\",\"status\":404,\"code\":\"object_not_found\"}")));

        deliverSubscription(pageId, TASKS_DS);

        assertThat(countMapped(pageId)).isZero();
        assertThat(countExecutables()).isZero();
    }

    @Test
    @DisplayName("scenario 5 — Cycles: a task referencing an unmapped cycle imports the cycle first (CA-5)")
    void unmapped_cycle_is_imported_before_the_task() {
        String cyclePageId = newPageId();
        String taskPageId = newPageId();
        NOTION.stubFor(get(urlEqualTo("/v1/pages/" + cyclePageId))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody(cyclePage(cyclePageId, "Sprint 2", "MCI", false,
                    "2026-07-07T14:00:00.000Z"))));

        deliverAutomation(taskPageId, taskPage(taskPageId, "Task in cycle", "Not started", false,
            "Task", "2026-07-07T15:00:00.000Z", cyclePageId));

        Map<String, Object> row = jdbcTemplate.queryForMap("""
            SELECT c.name AS cycle_name, c.type AS cycle_type
            FROM core_executable e
            JOIN core_cycle c ON c.id = e.cycle_id
            JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, taskPageId);
        assertThat(row.get("cycle_name")).isEqualTo("Sprint 2");
        assertThat(row.get("cycle_type")).isEqualTo("MCI");
        assertThat(countMapped(cyclePageId)).isEqualTo(1);
        assertThat(countMapped(taskPageId)).isEqualTo(1);
    }

    @Test
    @DisplayName("Cycles direct: an automation delivery of the Cycles DB upserts core_cycle (ADR-011)")
    void cycle_delivery_upserts_cycle() {
        String pageId = newPageId();

        deliverAutomation(pageId, cyclePage(pageId, "Q3 routine", "Routine", true,
            "2026-07-07T15:00:00.000Z"));

        Map<String, Object> row = jdbcTemplate.queryForMap("""
            SELECT c.name, c.type, c.status FROM core_cycle c
            JOIN sync_mappings m ON m.local_id = c.id
            WHERE m.external_id = ?
            """, pageId);
        assertThat(row.get("name")).isEqualTo("Q3 routine");
        assertThat(row.get("type")).isEqualTo("ROUTINE");
        assertThat(row.get("status")).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("bug #3 — a child cycle whose parent is already mapped populates core_cycle.parent_cycle_id (ADR-015)")
    void child_cycle_links_to_mapped_parent() {
        // Given a parent cycle already ingested and mapped
        String parentPageId = newPageId();
        deliverAutomation(parentPageId, cyclePage(parentPageId, "Objective A", "Objective", false,
            "2026-07-07T15:00:00.000Z"));
        UUID parentLocalId = localId(parentPageId);

        // When a child cycle arrives referencing the parent via Cycle Parent (Objective)
        String childPageId = newPageId();
        deliverAutomation(childPageId, cyclePageWithParent(childPageId, "Phase 1", "Phase", false,
            "2026-07-07T15:01:00.000Z", parentPageId));

        // Then the child's parent_cycle_id points to the parent's local id (was always NULL before the fix)
        assertThat(storedParentOf(childPageId)).isEqualTo(parentLocalId);
    }

    @Test
    @DisplayName("bug #3 — re-parenting a cycle in Notion updates core_cycle.parent_cycle_id")
    void reparenting_a_cycle_updates_parent() {
        // Given two candidate parents and a child linked to the first
        String parentA = newPageId();
        String parentB = newPageId();
        deliverAutomation(parentA, cyclePage(parentA, "Objective A", "Objective", false,
            "2026-07-07T15:00:00.000Z"));
        deliverAutomation(parentB, cyclePage(parentB, "Objective B", "Objective", false,
            "2026-07-07T15:00:00.000Z"));
        String childPageId = newPageId();
        deliverAutomation(childPageId, cyclePageWithParent(childPageId, "Phase 1", "Phase", false,
            "2026-07-07T15:01:00.000Z", parentA));
        assertThat(storedParentOf(childPageId)).isEqualTo(localId(parentA));

        // When the user re-parents the child to B
        deliverAutomation(childPageId, cyclePageWithParent(childPageId, "Phase 1", "Phase", false,
            "2026-07-07T15:05:00.000Z", parentB));

        // Then the stored parent switches to B
        assertThat(storedParentOf(childPageId)).isEqualTo(localId(parentB));
    }

    @Test
    @DisplayName("scenario 6 / CA-31 — burst with a duplicate and an out-of-order delivery converges to the latest state")
    void burst_converges_to_latest_state() {
        String pageId = newPageId();

        // Five rapid edits, one webhook each, delivered in FIFO order (MessageGroupId = page id).
        // Notion truncates last_edited_time to the minute, so all five share one timestamp —
        // convergence relies on the checksum discard, never on sub-minute ordering (CA-29).
        for (int edit = 1; edit <= 5; edit++) {
            String state = taskPage(pageId, "Edit " + edit, "In progress", false, "Task",
                "2026-07-07T15:00:00.000Z", null);
            // Copies of the same minute as the applied state are fetched again from the API
            NOTION.stubFor(get(urlEqualTo("/v1/pages/" + pageId))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(state)));
            deliver(automationEnvelope("burst-" + edit, pageId, state));
        }
        // A redelivery of the third webhook (same message_id) — consumer dedup must absorb it
        deliver(automationEnvelope("burst-3", pageId,
            taskPage(pageId, "Edit 3", "In progress", false, "Task",
                "2026-07-07T15:00:00.000Z", null)));
        // An out-of-order delivery from an earlier minute (new message_id, strictly older
        // last_edited_time) — the only case the monotonicity guard can and must discard
        deliver(automationEnvelope("burst-late", pageId,
            taskPage(pageId, "Edit 2", "In progress", false, "Task",
                "2026-07-07T14:59:00.000Z", null)));

        // Then: one executable, final state = the most recent edit, no duplicates, no regression
        assertThat(countExecutables()).isEqualTo(1);
        assertThat(countMapped(pageId)).isEqualTo(1);
        assertThat(mappedName(pageId)).isEqualTo("Edit 5");
        // Dedup recorded the 5 edits + the stale delivery; the duplicate never re-processed
        Integer processed = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM processed_message", Integer.class);
        assertThat(processed).isEqualTo(6);
        // Outbox carries only the net NOTION changes: 1 CREATE + 4 UPDATEs
        Integer notionEvents = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE source_system = 'NOTION'", Integer.class);
        assertThat(notionEvents).isEqualTo(5);
        // Every NOTION ingestion stages one SYSTEM reflection so the canonical Core state always
        // reaches Notion past the RF-17 loop guard — 5 processed deliveries → 5 SYSTEM events.
        Integer systemEvents = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE source_system = 'SYSTEM'", Integer.class);
        assertThat(systemEvents).isEqualTo(5);
    }

    @Test
    @DisplayName("ADR-012 D1 — renaming in Notion never regresses a richer domain status (loss-aware merge)")
    void rename_does_not_regress_domain_status() {
        // Given a synced task whose domain status is richer than Notion can express:
        // PLANNED projects to "Not started".
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Original", "Not started", false, "Task",
            "2026-07-07T15:00:00.000Z", null));
        jdbcTemplate.update("""
            UPDATE core_executable SET status = 'PLANNED'
            WHERE id = (SELECT local_id FROM sync_mappings WHERE external_id = ?)
            """, pageId);

        // When the user only renames the page (Status still projects as "Not started")
        deliverAutomation(pageId, taskPage(pageId, "Renamed", "Not started", false, "Task",
            "2026-07-07T15:01:00.000Z", null));

        // Then the rename applies and the loss-aware merge keeps the richer domain status
        Map<String, Object> row = jdbcTemplate.queryForMap("""
            SELECT e.name, e.status
            FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, pageId);
        assertThat(row.get("name")).isEqualTo("Renamed");
        assertThat(row.get("status")).isEqualTo("PLANNED");
    }

    @Test
    @DisplayName("#66a — on-event ingestion recomputes and persists the Priority Score of the mapped row")
    void ingestion_recomputes_priority_score() {
        // Given a task carrying an Impact (so the recomputed priority is > 0). The score is now scored
        // on the persisted merged row after the upsert (ADR-020, D2), on the CREATE itself.
        String pageId = newPageId();
        deliverAutomation(pageId, impactfulTaskPage(pageId, "Scored", "2026-07-07T15:00:00.000Z",
            "Critical"));

        // When a later edit re-ingests the persisted row (scored again on the merged state)
        deliverAutomation(pageId, impactfulTaskPage(pageId, "Scored again",
            "2026-07-07T15:05:00.000Z", "Critical"));

        // Then the SYSTEM-owned score columns are populated by the recompute
        Map<String, Object> row = jdbcTemplate.queryForMap("""
            SELECT e.priority_score, e.urgency_score, e.priority_computed_at
            FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, pageId);
        // impact Critical (5) -> normalized 1.0 * 0.4 weight = 0.4, so priority is a real positive value
        assertThat((Double) row.get("priority_score")).isNotNull().isGreaterThan(0.0);
        // urgency is persisted raw on the 0-6 source scale (a TASK has no end boundary -> 0, DR-01)
        assertThat((Double) row.get("urgency_score")).isNotNull();
        assertThat(row.get("priority_computed_at")).isNotNull();
    }

    @Test
    @DisplayName("#66a IT-a — a Notion edit that moves the score stages exactly one SYSTEM reflection, never one per rule")
    void moving_edit_stages_exactly_one_system_reflection() {
        // Given a scored, mapped task (its score already settled on CREATE)
        String pageId = newPageId();
        deliverAutomation(pageId, impactfulTaskPage(pageId, "Scored", "2026-07-07T15:00:00.000Z",
            "Low"));
        jdbcTemplate.update("DELETE FROM outbox_events");

        // When an edit moves the score (impact Low -> Critical changes the priority)
        deliverAutomation(pageId, impactfulTaskPage(pageId, "Scored", "2026-07-07T15:05:00.000Z",
            "Critical"));

        // Then exactly one SYSTEM reflection is staged (the fan-out that produced ~8 is gone),
        // alongside the single NOTION event for the Apple write-back
        Integer systemEvents = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE source_system = 'SYSTEM' AND aggregate_id = ?",
            Integer.class, localId(pageId).toString());
        assertThat(systemEvents).isEqualTo(1);
        Integer notionEvents = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE source_system = 'NOTION' AND aggregate_id = ?",
            Integer.class, localId(pageId).toString());
        assertThat(notionEvents).isEqualTo(1);
    }

    @Test
    @DisplayName("#66a IT-b — the recompute scores the merged (post-upsert) row, not the stale pre-merge one")
    void recompute_scores_the_merged_state() {
        // Given a task first ingested with a low impact, so its persisted score reflects impact Low
        String pageId = newPageId();
        deliverAutomation(pageId, impactfulTaskPage(pageId, "Task", "2026-07-07T15:00:00.000Z",
            "Low"));
        double lowImpactScore = persistedPriority(pageId);

        // When an edit raises the impact to Critical
        deliverAutomation(pageId, impactfulTaskPage(pageId, "Task", "2026-07-07T15:05:00.000Z",
            "Critical"));

        // Then the persisted score is the one for the MERGED impact (Critical), not the pre-merge Low.
        // Against the pre-reorder code the rescore read the stale row and this stays at the Low score.
        double criticalImpactScore = persistedPriority(pageId);
        // Critical (5) -> impactN 1.0 * 0.4 = 0.4; Low (2) -> impactN 0.25 * 0.4 = 0.1
        assertThat(criticalImpactScore).isGreaterThan(lowImpactScore);
        assertThat(criticalImpactScore).isCloseTo(0.4, within(1e-9));
    }

    @Test
    @DisplayName("#66a IT-c — the SYSTEM-mirrored snapshot (score in the page) echoes back as SKIPPED_ECHO on re-ingest")
    void system_reflection_echo_is_discarded() {
        // Given a scored, mapped task whose SYSTEM-owned score has settled in the DB
        String pageId = newPageId();
        deliverAutomation(pageId, impactfulTaskPage(pageId, "Scored", "2026-07-07T15:00:00.000Z",
            "Critical"));
        double priority = persistedPriority(pageId);
        double urgency = persistedUrgency(pageId);

        // When the SYSTEM propagator's write reaches Notion, the mapping checksum it stores includes
        // the Priority Score / Urgence (they are in the canonical checksum). The first re-ingest of
        // that mirrored page settles that score-inclusive checksum...
        SyncOutcome mirrored = applyPage(mirrorPage(pageId, "Scored", "2026-07-07T15:04:00.000Z",
            "Critical", priority, urgency));
        assertThat(mirrored).isEqualTo(SyncOutcome.UPDATED);
        jdbcTemplate.update("DELETE FROM outbox_events");

        // ...so the identical echo that follows is discarded by checksum — the one-hop loop is closed.
        // Were priority_score / urgency_score absent from the checksum, this echo would not converge.
        SyncOutcome echo = applyPage(mirrorPage(pageId, "Scored", "2026-07-07T15:05:00.000Z",
            "Critical", priority, urgency));

        assertThat(echo).isEqualTo(SyncOutcome.SKIPPED_ECHO);
        assertThat(countOutbox()).isZero();
    }

    @Test
    @DisplayName("#66a — a Notion edit of the score is ignored: the domain-computed value is authoritative")
    void notion_score_edit_is_ignored() {
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Owned", "Not started", false, "Task",
            "2026-07-07T15:00:00.000Z", null));
        // The domain owns a computed score
        jdbcTemplate.update("""
            UPDATE core_executable SET priority_score = 0.42, urgency_score = 2.0
            WHERE id = (SELECT local_id FROM sync_mappings WHERE external_id = ?)
            """, pageId);

        // A webhook carrying a user-typed score (no due date -> recompute yields urgency 0)
        deliverAutomation(pageId, scoredTaskPage(pageId, "Owned", "2026-07-07T15:05:00.000Z",
            0.99, 6.0));

        Map<String, Object> row = jdbcTemplate.queryForMap("""
            SELECT e.priority_score, e.urgency_score
            FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, pageId);
        // The inbound 0.99 / 6.0 never landed: priority is the domain recompute, not the Notion value
        assertThat((Double) row.get("priority_score")).isNotEqualTo(0.99);
        assertThat((Double) row.get("urgency_score")).isNotEqualTo(6.0);
    }

    @Test
    @DisplayName("CA-20 — a webhook with state identical to the last synced one is discarded by checksum")
    void identical_state_is_discarded() {
        String pageId = newPageId();
        deliverAutomation(pageId, taskPage(pageId, "Stable", "Not started", false, "Task",
            "2026-07-07T15:00:00.000Z", null));
        // A first UPDATE lets the priority (computed lazily on the persisted row) settle, so the
        // checksum stored afterwards already includes the stable score (#66a).
        deliverAutomation(pageId, taskPage(pageId, "Stable", "Not started", false, "Task",
            "2026-07-07T15:05:00.000Z", null));
        int outboxAfterWarmup = countOutbox();

        // Now a truly-identical webhook (same state and score) is discarded by checksum — no new event
        deliverAutomation(pageId, taskPage(pageId, "Stable", "Not started", false, "Task",
            "2026-07-07T15:10:00.000Z", null));

        assertThat(countOutbox()).isEqualTo(outboxAfterWarmup);
        assertThat(countExecutables()).isEqualTo(1);
    }

    private int countOutbox() {
        Integer count = jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class);
        return count == null ? 0 : count;
    }

    @Test
    @DisplayName("CA-19 — a redelivered envelope (same message_id) is idempotent via processed_message")
    void duplicate_envelope_is_deduplicated() {
        String pageId = newPageId();
        String envelope = automationEnvelope("dup-1", pageId,
            taskPage(pageId, "Once", "Not started", false, "Task",
                "2026-07-07T15:00:00.000Z", null));

        deliver(envelope);
        deliver(envelope);

        Integer processed = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM processed_message WHERE message_id = 'dup-1'", Integer.class);
        assertThat(processed).isEqualTo(1);
        assertThat(countExecutables()).isEqualTo(1);
        // The single processed CREATE stages one NOTION event plus one SYSTEM score reflection (the
        // freshly persisted row's NULL -> 0 score move, #66a); the redelivery is deduplicated.
        Integer notionEvents = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE source_system = 'NOTION'", Integer.class);
        assertThat(notionEvents).isEqualTo(1);
        Integer systemEvents = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM outbox_events WHERE source_system = 'SYSTEM'", Integer.class);
        assertThat(systemEvents).isEqualTo(1);
    }

    @Test
    @DisplayName("CA-1 — deliveries of an unmapped database are discarded with a log and never routed")
    void unmapped_database_is_discarded() {
        String pageId = newPageId();
        deliver("""
            {"source_system":"NOTION","message_id":"foreign-1","delivery_channel":"automation",
             "timestamp":"2026-07-07T15:00:00Z",
             "payload":{"source":{"type":"automation"},"data":{"object":"page","id":"%s",
               "parent":{"type":"database_id","database_id":"ffffffffffffffffffffffffffffffff"},
               "properties":{}}}}
            """.formatted(pageId));

        Integer processed = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM processed_message", Integer.class);
        assertThat(processed).isZero();
        assertThat(countExecutables()).isZero();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void deliver(String envelopeBody) {
        consumer.onMessage(envelopeBody);
    }

    private void deliverAutomation(String pageId, String pageJson) {
        deliver(automationEnvelope(UUID.randomUUID().toString(), pageId, pageJson));
    }

    private void deliverSubscription(String pageId, String dataSourceId) {
        deliver("""
            {"source_system":"NOTION","message_id":"%s","delivery_channel":"subscription",
             "timestamp":"2026-07-07T15:00:00Z",
             "payload":{"id":"%s","type":"page.properties_updated",
               "entity":{"id":"%s","type":"page"},
               "data":{"parent":{"id":"%s","type":"data_source"}}}}
            """.formatted(UUID.randomUUID(), UUID.randomUUID(), pageId, dataSourceId));
    }

    private static String automationEnvelope(String messageId, String pageId, String pageJson) {
        return """
            {"source_system":"NOTION","message_id":"%s","delivery_channel":"automation",
             "timestamp":"2026-07-07T15:00:00Z",
             "payload":{"source":{"type":"automation","automation_id":"auto-1"},"data":%s}}
            """.formatted(messageId, pageJson);
    }

    private String taskPage(String pageId, String name, String status, boolean complete,
                            String type, String lastEditedTime, String cyclePageId) {
        String cycleRelation = cyclePageId != null
            ? ",\"Cycle\":{\"type\":\"relation\",\"relation\":[{\"id\":\"" + cyclePageId + "\"}]}"
            : "";
        return """
            {"object":"page","id":"%s","last_edited_time":"%s","archived":false,"in_trash":false,
             "parent":{"type":"database_id","database_id":"%s"},
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"%s"}]},
               "Status":{"type":"status","status":{"name":"%s"}},
               "Complete":{"type":"checkbox","checkbox":%s},
               "Type":{"type":"select","select":{"name":"%s"}}%s}}
            """.formatted(pageId, lastEditedTime, TASKS_DB, name, status, complete, type, cycleRelation);
    }

    private String impactfulTaskPage(String pageId, String name, String lastEditedTime,
                                     String impactOption) {
        return """
            {"object":"page","id":"%s","last_edited_time":"%s","archived":false,"in_trash":false,
             "parent":{"type":"database_id","database_id":"%s"},
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"%s"}]},
               "Status":{"type":"status","status":{"name":"Not started"}},
               "Complete":{"type":"checkbox","checkbox":false},
               "Type":{"type":"select","select":{"name":"Task"}},
               "Impact":{"type":"select","select":{"name":"%s"}}}}
            """.formatted(pageId, lastEditedTime, TASKS_DB, name, impactOption);
    }

    private String scoredTaskPage(String pageId, String name, String lastEditedTime,
                                  double priority, double urgency) {
        return """
            {"object":"page","id":"%s","last_edited_time":"%s","archived":false,"in_trash":false,
             "parent":{"type":"database_id","database_id":"%s"},
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"%s"}]},
               "Status":{"type":"status","status":{"name":"Not started"}},
               "Complete":{"type":"checkbox","checkbox":false},
               "Type":{"type":"select","select":{"name":"Task"}},
               "Priority Score":{"type":"number","number":%s},
               "Urgence":{"type":"number","number":%s}}}
            """.formatted(pageId, lastEditedTime, TASKS_DB, name, priority, urgency);
    }

    private String cyclePage(String pageId, String name, String type, boolean inactive,
                             String lastEditedTime) {
        return """
            {"object":"page","id":"%s","last_edited_time":"%s","archived":false,"in_trash":false,
             "parent":{"type":"database_id","database_id":"%s"},
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"%s"}]},
               "Type":{"type":"select","select":{"name":"%s"}},
               "Date":{"type":"date","date":{"start":"2026-07-01","end":"2026-07-14"}},
               "Inactive":{"type":"checkbox","checkbox":%s}}}
            """.formatted(pageId, lastEditedTime, CYCLES_DB, name, type, inactive);
    }

    private String cyclePageWithParent(String pageId, String name, String type, boolean inactive,
                                       String lastEditedTime, String parentPageId) {
        return """
            {"object":"page","id":"%s","last_edited_time":"%s","archived":false,"in_trash":false,
             "parent":{"type":"database_id","database_id":"%s"},
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"%s"}]},
               "Type":{"type":"select","select":{"name":"%s"}},
               "Date":{"type":"date","date":{"start":"2026-07-01","end":"2026-07-14"}},
               "Inactive":{"type":"checkbox","checkbox":%s},
               "Cycle Parent (Objective)":{"type":"relation","relation":[{"id":"%s"}]}}}
            """.formatted(pageId, lastEditedTime, CYCLES_DB, name, type, inactive, parentPageId);
    }

    private UUID storedParentOf(String pageId) {
        return jdbcTemplate.queryForObject("""
            SELECT c.parent_cycle_id FROM core_cycle c JOIN sync_mappings m ON m.local_id = c.id
            WHERE m.external_id = ?
            """, UUID.class, pageId);
    }

    private String trashedPage(String pageId, String lastEditedTime) {
        return """
            {"object":"page","id":"%s","last_edited_time":"%s","archived":false,"in_trash":true,
             "parent":{"type":"database_id","database_id":"%s"},"properties":{}}
            """.formatted(pageId, lastEditedTime, TASKS_DB);
    }

    /** The page a SYSTEM score reflection mirrors to Notion: Impact plus the domain-owned score pair. */
    private String mirrorPage(String pageId, String name, String lastEditedTime, String impactOption,
                              double priority, double urgency) {
        return """
            {"object":"page","id":"%s","last_edited_time":"%s","archived":false,"in_trash":false,
             "parent":{"type":"database_id","database_id":"%s"},
             "properties":{
               "Name":{"type":"title","title":[{"plain_text":"%s"}]},
               "Status":{"type":"status","status":{"name":"Not started"}},
               "Complete":{"type":"checkbox","checkbox":false},
               "Type":{"type":"select","select":{"name":"Task"}},
               "Impact":{"type":"select","select":{"name":"%s"}},
               "Priority Score":{"type":"number","number":%s},
               "Urgence":{"type":"number","number":%s}}}
            """.formatted(pageId, lastEditedTime, TASKS_DB, name, impactOption, priority, urgency);
    }

    /** Parses one Tasks page and applies it directly, returning the sync decision. */
    private SyncOutcome applyPage(String pageJson) {
        try {
            NotionTaskPage page = pageParser.parseTask(objectMapper.readTree(pageJson));
            return taskSyncService.apply(page);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to apply page", ex);
        }
    }

    private UUID localId(String pageId) {
        return jdbcTemplate.queryForObject(
            "SELECT local_id FROM sync_mappings WHERE external_system = 'NOTION' AND external_id = ?",
            UUID.class, pageId);
    }

    private double persistedPriority(String pageId) {
        return jdbcTemplate.queryForObject("""
            SELECT e.priority_score FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, Double.class, pageId);
    }

    private double persistedUrgency(String pageId) {
        return jdbcTemplate.queryForObject("""
            SELECT e.urgency_score FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, Double.class, pageId);
    }

    private String mappedName(String pageId) {
        return jdbcTemplate.queryForObject("""
            SELECT e.name FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, String.class, pageId);
    }

    private String mappedStatus(String pageId) {
        return jdbcTemplate.queryForObject("""
            SELECT e.status FROM core_executable e JOIN sync_mappings m ON m.local_id = e.id
            WHERE m.external_id = ?
            """, String.class, pageId);
    }

    private int countMapped(String pageId) {
        Integer count = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM sync_mappings WHERE external_system = 'NOTION' AND external_id = ?",
            Integer.class, pageId);
        return count == null ? 0 : count;
    }

    private int countExecutables() {
        // Excludes the ADR-039 TIME_BLOCK accounting rows (e.g. the FOCUS block auto-opened when a
        // task is activated): this counter asserts the task inventory, not its scheduling containers.
        Integer count = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM core_executable WHERE type <> 'TIME_BLOCK'", Integer.class);
        return count == null ? 0 : count;
    }

    private static String newPageId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
