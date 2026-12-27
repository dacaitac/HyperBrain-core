package com.hyperbrain.cognitive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hyperbrain.cognitive.domain.model.LlmPrompt;
import com.hyperbrain.cognitive.domain.port.out.LlmGateway;
import com.hyperbrain.planner.application.AgendaGenerationService;
import com.hyperbrain.planner.domain.model.DayTemplate;
import com.hyperbrain.planner.domain.model.OccupiedInterval;
import com.hyperbrain.planner.domain.model.TemplateSlot;
import com.hyperbrain.support.DataFixture;
import com.hyperbrain.support.PlannerBlockView;
import com.hyperbrain.support.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end of the propose-then-validate cycle (HU-01c H3) against a real PostgreSQL, driven by a
 * deterministic {@link LlmGateway} stub (no real model). The feature flag is on for this context only;
 * the stub returns canned proposals so the seam — {@code floor → propose → wall guard → materialize},
 * and the DEGRADED fallback — is exercised whole. Zero real LLM traffic.
 */
@IntegrationTest
@TestPropertySource(properties = "app.features.cognitive.llm-proposal.enabled=true")
@Import(AgendaProposalCycleIT.StubGatewayConfig.class)
@DisplayName("AgendaProposalCycle — propose → validate → materialize / DEGRADED (H3, stub gateway)")
class AgendaProposalCycleIT {

    private static final java.util.UUID USER = DataFixture.SYSTEM_USER_ID;
    private static final ZoneOffset UTC = ZoneOffset.UTC;
    private static final LocalDate DAY = LocalDate.of(2026, 7, 10);
    private static final OffsetDateTime NOON = OffsetDateTime.of(2026, 7, 10, 12, 0, 0, 0, UTC);
    private static final String COACH_NOTE = "coached by llm";

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AgendaGenerationService service;
    @Autowired private StubGateway gateway;

    @BeforeEach
    void cleanState() throws Exception {
        PlannerBlockView.create(jdbcTemplate);
        jdbcTemplate.update("DELETE FROM outbox_events");
        jdbcTemplate.update("DELETE FROM tel_sleep_record");
        jdbcTemplate.update("DELETE FROM core_execution_profile");
        jdbcTemplate.update("UPDATE core_executable SET imputed_time_block_id = NULL");
        jdbcTemplate.update("DELETE FROM core_time_block");
        jdbcTemplate.update("DELETE FROM core_executable");
        jdbcTemplate.update("DELETE FROM core_cycle");
        jdbcTemplate.update("UPDATE sys_user SET settings = '{}'::jsonb WHERE id = ?", USER);
        try (var conn = jdbcTemplate.getDataSource().getConnection()) {
            DataFixture.insertSystemUser(conn);
        }
        jdbcTemplate.update("UPDATE sys_user SET timezone = 'UTC' WHERE id = ?", USER);
        gateway.reset();
    }

    @Test
    @DisplayName("a valid LLM proposal is materialized as-is (coach note lands on the block reason)")
    void valid_proposal_materializes() {
        insertTask("High", 0.9, 60);
        insertTask("Low", 0.3, 60);
        // Stub: keep every candidate id the prompt lists, attaching the coach note — proving the LLM
        // path ran (the floor would have written its own placement reason instead).
        gateway.respondWith(prompt -> keepAll(prompt, COACH_NOTE));

        service.generate(USER, DAY, UTC, NOON, false);

        List<String> reasons = jdbcTemplate.queryForList(
            "SELECT reason FROM planner_blocks WHERE origin = 'PLANNER' AND status = 'PLANNED'",
            String.class);
        // The note is now one paragraph of the block's whole note — which also carries what the block
        // holds, the day's criterion and the standing deletion warning, all of which used to be
        // assembled inside the planner's own delivery channel and now live on the block itself.
        assertThat(reasons).isNotEmpty().allMatch(reason -> reason.contains(COACH_NOTE));
    }

    @Test
    @DisplayName("an invalid LLM completion degrades to the humanized floor — the day still materializes")
    void invalid_completion_degrades_to_floor() {
        insertTask("High", 0.9, 60);
        insertTask("Low", 0.3, 60);
        gateway.respondWith(prompt -> "I'm sorry, I can't do that.");

        service.generate(USER, DAY, UTC, NOON, false);

        List<String> reasons = jdbcTemplate.queryForList(
            "SELECT reason FROM planner_blocks WHERE origin = 'PLANNER' AND status = 'PLANNED'",
            String.class);
        // The floor still planned both tasks; none carries the (never-applied) coach note.
        assertThat(reasons).isNotEmpty().noneMatch(reason -> reason.contains(COACH_NOTE));
    }

    @Test
    @DisplayName("a proposal that drops the WIG degrades — the WIG lead measure keeps its block")
    void wig_drop_degrades_to_floor() {
        java.util.UUID mci = insertCycle();
        java.util.UUID wig = insertLeadMeasure("Predictive action", mci, 0.5);
        insertTask("Whirlwind", 0.99, 60);
        gateway.respondWith(prompt -> dropAll(prompt)); // dropping the WIG breaches WIG_PROTECTED

        service.generate(USER, DAY, UTC, NOON, false);

        Integer wigBlocks = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM planner_blocks WHERE executable_id = ?", Integer.class, wig);
        assertThat(wigBlocks).isEqualTo(1); // DEGRADED to the floor, which reserves the WIG
    }

    @Test
    @DisplayName("multi-day replan (prod case): an over-dropping LLM degrades each day to the floor — "
        + "today stays full, not 2 blocks")
    void replan_over_drop_keeps_today_full() {
        jdbcTemplate.update("UPDATE sys_user SET timezone = 'America/Bogota' WHERE id = ?", USER);
        jdbcTemplate.update("DELETE FROM planner_agenda_materialization");
        java.time.ZoneId bogota = java.time.ZoneId.of("America/Bogota");
        for (int i = 0; i < 15; i++) {
            insertTaskDueOn("Task " + i, 0.90 - i * 0.01, 30, LocalDate.of(2026, 7, 22));
        }
        // The LLM drops every candidate every day (the pathology that produced "today → 2"). The backstop
        // sees > max-drop-fraction and degrades each day to the humanized floor, which fills today.
        gateway.respondWith(this::dropAll);
        OffsetDateTime occurredAt = OffsetDateTime.of(2026, 7, 22, 9, 23, 36, 0, UTC); // 04:23 Bogota

        service.materializeReplanIfNew(USER, occurredAt, bogota);

        int today = localDayCount(bogota, 2026, 7, 22);
        int tomorrow = localDayCount(bogota, 2026, 7, 23);
        assertThat(today).isGreaterThan(tomorrow);   // today's work stays on today, never spilled forward
        assertThat(today).isGreaterThan(5);           // a full-ish day — never the gutted 2
    }

    @Test
    @DisplayName("multi-day replan: a keep-all LLM keeps the floor's coherent distribution — bulk today, "
        + "overflow tomorrow (drops never cascade the whole day)")
    void replan_keep_all_spreads_coherently() {
        jdbcTemplate.update("UPDATE sys_user SET timezone = 'America/Bogota' WHERE id = ?", USER);
        jdbcTemplate.update("DELETE FROM planner_agenda_materialization");
        java.time.ZoneId bogota = java.time.ZoneId.of("America/Bogota");
        for (int i = 0; i < 15; i++) {
            insertTaskDueOn("Task " + i, 0.90 - i * 0.01, 30, LocalDate.of(2026, 7, 22));
        }
        gateway.respondWith(prompt -> keepAll(prompt, null));
        OffsetDateTime occurredAt = OffsetDateTime.of(2026, 7, 22, 9, 23, 36, 0, UTC); // 04:23 Bogota

        service.materializeReplanIfNew(USER, occurredAt, bogota);

        assertThat(localDayCount(bogota, 2026, 7, 22))
            .isGreaterThan(localDayCount(bogota, 2026, 7, 23));
        assertThat(localDayCount(bogota, 2026, 7, 22)).isGreaterThan(5);
    }

    private int localDayCount(java.time.ZoneId zone, int year, int month, int day) {
        OffsetDateTime start = java.time.LocalDate.of(year, month, day).atStartOfDay(zone).toOffsetDateTime();
        Integer n = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM planner_blocks WHERE origin = 'PLANNER' AND status = 'PLANNED' "
                + "AND date_start >= ? AND date_start < ?", Integer.class, start, start.plusDays(1));
        return n == null ? 0 : n;
    }

    @Test
    @DisplayName("bypass: an accepted arrangement materializes exactly as proposed, overlaps and all "
        + "(the floor validator never re-shuffles it)")
    void accepted_llm_arrangement_materializes_as_is() {
        // Enough work that the day reaches its midday bands, whose hours overlap once the lunch band is
        // widened to the plausible hours of the meal it holds. The model then pushes every block to the
        // earliest instant its own band allows — a legal arrangement that yields overlapping blocks.
        // Block-vs-block overlap is the model's authority, not a bounded wall, so the guard accepts it
        // and the AgendaValidator is bypassed; the deterministic floor would have stripped the second.
        for (int i = 0; i < 8; i++) {
            insertTask("Task " + i, 0.90 - i * 0.01, 30);
        }
        gateway.respondWith(this::moveEachToItsBandStart);

        service.generate(USER, DAY, UTC, NOON, false);

        List<OccupiedInterval> windows = plannerBlockWindows();
        assertThat(windows).hasSizeGreaterThan(5);
        assertThat(windows).anySatisfy(window -> assertThat(windows)
            .anyMatch(other -> other != window && other.overlaps(window.start(), window.end())));
    }

    @Test
    @DisplayName("a block moved out of the band it was born in degrades the day to the floor")
    void accepted_llm_may_not_leave_the_band() {
        // Production case (2026-08-08): «Casa» — the evening band — came out at seven in the morning,
        // the band travelling with the movement, so the day was named after a shape it had lost. The
        // model may retime a block anywhere inside its band; leaving it is a wall breach.
        insertTask("Work", 0.9, 60);
        OffsetDateTime bandLess = OffsetDateTime.of(2026, 7, 10, 21, 30, 0, 0, UTC);
        gateway.respondWith(prompt -> moveAllOnto(prompt, bandLess, bandLess.plusMinutes(30)));

        service.generate(USER, DAY, UTC, NOON, false);

        // The day still materializes — degraded to the floor, which never places outside a band.
        assertThat(plannerBlockWindows())
            .isNotEmpty()
            .noneMatch(window -> window.start().isEqual(bandLess));
    }

    @Test
    @DisplayName("an accepted arrangement may never land on a block the user owns: the proposal is "
        + "degraded and the floor plans around the wall")
    void accepted_llm_may_not_land_on_a_user_block() {
        // Production case (2026-08-08): Daniel's own «WakeUP» block holds 08:00–09:00, the floor lays its
        // windows around it correctly — and the LLM then moved a block straight on top of it. Overlapping
        // another PLANNED block is the model's arrangement authority; overlapping a window its owner
        // reserved is not, and the guard is the only thing standing between the two.
        insertUserBlock("WakeUP", OffsetDateTime.of(2026, 7, 10, 8, 0, 0, 0, UTC),
            OffsetDateTime.of(2026, 7, 10, 9, 0, 0, 0, UTC));
        insertTask("Work", 0.9, 60);
        gateway.respondWith(prompt -> moveAllOnto(prompt,
            OffsetDateTime.of(2026, 7, 10, 8, 0, 0, 0, UTC),
            OffsetDateTime.of(2026, 7, 10, 9, 0, 0, 0, UTC)));

        service.generate(USER, DAY, UTC, NOON, false);

        assertThat(plannerBlockWindows())
            .isNotEmpty()  // the day still materializes: the proposal degrades, it does not empty the day
            .noneMatch(window -> window.overlaps(
                OffsetDateTime.of(2026, 7, 10, 8, 0, 0, 0, UTC),
                OffsetDateTime.of(2026, 7, 10, 9, 0, 0, 0, UTC)));
    }

    @Test
    @DisplayName("DEGRADED path runs the floor validator: an invalid completion yields the floor's "
        + "non-overlapping, wall-respecting blocks")
    void degraded_path_runs_floor_validator() {
        // A read-only AGENDA wall 07:00–09:00; a task the floor must place around it. On DEGRADED (invalid
        // completion) the day is the humanized floor, which passes through the AgendaValidator — so the
        // block never lands on the wall.
        insertAgendaEvent(OffsetDateTime.of(2026, 7, 10, 7, 0, 0, 0, UTC),
            OffsetDateTime.of(2026, 7, 10, 9, 0, 0, 0, UTC));
        java.util.UUID task = insertTask("Work", 0.9, 60);
        gateway.respondWith(prompt -> "not json at all");

        service.generate(USER, DAY, UTC, NOON, false);

        OffsetDateTime blockStart = jdbcTemplate.queryForObject(
            "SELECT date_start FROM planner_blocks WHERE executable_id = ?", OffsetDateTime.class, task);
        assertThat(blockStart).isAfterOrEqualTo(OffsetDateTime.of(2026, 7, 10, 9, 0, 0, 0, UTC));
    }

    @Test
    @DisplayName("two runs over the same state, with the same model, produce the same day")
    void the_cycle_is_deterministic_across_runs() {
        // Bands are resolved per run from the template, the wake and the bounds — nothing about them is
        // carried over — so a redelivery of the same morning must converge instead of walking the day
        // forward one band at a time.
        for (int i = 0; i < 6; i++) {
            insertTask("Task " + i, 0.90 - i * 0.01, 30);
        }
        gateway.respondWith(this::moveEachToItsBandStart);

        service.generate(USER, DAY, UTC, NOON, false);
        List<OccupiedInterval> first = sortedPlannerBlockWindows();
        service.generate(USER, DAY, UTC, NOON, false);
        List<OccupiedInterval> second = sortedPlannerBlockWindows();

        assertThat(first).isNotEmpty();
        assertThat(second).usingRecursiveComparison().isEqualTo(first);
    }

    @Test
    @DisplayName("every candidate reaches the model with the band it was born in, and the band holds "
        + "the placement the floor already made")
    void every_candidate_carries_a_band_that_holds_its_own_window() {
        // The invariant the guard leans on, end to end and through the real wiring: if a band ever came
        // out narrower than the window the floor laid, the model would be told a rule it cannot obey
        // without moving the block off the hours the floor chose, and any faithful proposal would
        // degrade the day. Asserted on the prompt, which is the only place both are stated together.
        for (int i = 0; i < 6; i++) {
            insertTask("Task " + i, 0.90 - i * 0.01, 30);
        }
        List<JsonNode> stated = new java.util.ArrayList<>();
        gateway.respondWith(prompt -> {
            stated.addAll(candidateBlocks(prompt, new ObjectMapper()));
            return keepAll(prompt, COACH_NOTE);
        });

        service.generate(USER, DAY, UTC, NOON, false);

        assertThat(stated).isNotEmpty();
        assertThat(stated).allSatisfy(candidate -> {
            JsonNode band = candidate.get("band");
            assertThat(band).as("band of block %s", candidate.get("block_id").asText()).isNotNull();
            assertThat(OffsetDateTime.parse(band.get("earliest_start").asText()))
                .isBeforeOrEqualTo(OffsetDateTime.parse(candidate.get("start").asText()));
            assertThat(OffsetDateTime.parse(band.get("latest_end").asText()))
                .isAfterOrEqualTo(OffsetDateTime.parse(candidate.get("end").asText()));
        });
        // The band is named as a human reads the day, never by the technical slot key.
        List<String> readableLabels = DayTemplate.DEFAULT.slots().stream()
            .map(TemplateSlot::label).toList();
        assertThat(stated).extracting(candidate -> candidate.get("band").get("name").asText())
            .isSubsetOf(readableLabels);
    }

    // ─── stub proposal builders (read the run's block ids from the prompt's control data) ─────────

    /**
     * Every candidate pushed to the earliest instant its own band allows, keeping its duration — a
     * legal arrangement no floor would produce, and the shape of a model using its full retiming
     * authority without ever leaving a band.
     */
    private String moveEachToItsBandStart(LlmPrompt prompt) {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        ArrayNode decisions = root.putArray("decisions");
        for (JsonNode candidate : candidateBlocks(prompt, mapper)) {
            JsonNode band = candidate.get("band");
            OffsetDateTime start = OffsetDateTime.parse(candidate.get("start").asText());
            OffsetDateTime end = OffsetDateTime.parse(candidate.get("end").asText());
            OffsetDateTime bandStart = band == null
                ? start : OffsetDateTime.parse(band.get("earliest_start").asText());
            ObjectNode decision = decisions.addObject();
            decision.put("block_id", candidate.get("block_id").asText());
            decision.put("placement", "MOVE");
            decision.put("start", bandStart.toString());
            decision.put("end", bandStart.plusMinutes(
                java.time.Duration.between(start, end).toMinutes()).toString());
        }
        try {
            return mapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }


    /** Every candidate moved onto one and the same window — the shape of a model ignoring a wall. */
    private String moveAllOnto(LlmPrompt prompt, OffsetDateTime start, OffsetDateTime end) {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        ArrayNode decisions = root.putArray("decisions");
        for (java.util.UUID blockId : candidateIds(prompt, mapper)) {
            ObjectNode decision = decisions.addObject();
            decision.put("block_id", blockId.toString());
            decision.put("placement", "MOVE");
            decision.put("start", start.toString());
            decision.put("end", end.toString());
        }
        try {
            return mapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String keepAll(LlmPrompt prompt, String note) {
        return proposal(prompt, "KEEP", note);
    }

    private String dropAll(LlmPrompt prompt) {
        return proposal(prompt, "DROP", null);
    }

    private String proposal(LlmPrompt prompt, String placement, String note) {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        ArrayNode decisions = root.putArray("decisions");
        for (java.util.UUID blockId : candidateIds(prompt, mapper)) {
            ObjectNode decision = decisions.addObject();
            decision.put("block_id", blockId.toString());
            decision.put("placement", placement);
            if (note != null) {
                decision.put("coach_note", note);
            }
        }
        try {
            return mapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private List<java.util.UUID> candidateIds(LlmPrompt prompt, ObjectMapper mapper) {
        List<java.util.UUID> ids = new java.util.ArrayList<>();
        for (JsonNode block : candidateBlocks(prompt, mapper)) {
            ids.add(java.util.UUID.fromString(block.get("block_id").asText()));
        }
        return ids;
    }

    /** The run's candidate blocks as the prompt states them: geometry, flags and band. */
    private List<JsonNode> candidateBlocks(LlmPrompt prompt, ObjectMapper mapper) {
        try {
            String user = prompt.user();
            String controlData = user.substring(user.indexOf('{'), user.lastIndexOf('}') + 1);
            JsonNode root = mapper.readTree(controlData);
            List<JsonNode> blocks = new java.util.ArrayList<>();
            root.get("candidate_blocks").forEach(blocks::add);
            return blocks;
        } catch (Exception ex) {
            throw new IllegalStateException("stub could not read the candidates from the prompt", ex);
        }
    }

    // ─── fixtures ────────────────────────────────────────────────────────────────

    /**
     * A task dated FOR the day under test — the admission rule takes the day's own items and nothing
     * else (ADR-040 D3, as amended), so a dateless task would never reach the proposal at all. DR-01
     * puts a TASK's due date in {@code start_time}.
     */
    private java.util.UUID insertTask(String name, double priority, int estimatedMinutes) {
        return insertTaskDueOn(name, priority, estimatedMinutes, DAY);
    }

    private java.util.UUID insertTaskDueOn(String name, double priority, int estimatedMinutes,
                                           LocalDate dueDay) {
        java.util.UUID id = java.util.UUID.randomUUID();
        jdbcTemplate.update("""
            INSERT INTO core_executable (id, user_id, name, type, status, priority_score, start_time)
            VALUES (?, ?, ?, 'TASK', 'TODO', ?, ?)
            """, id, USER, name, priority, dueDay.atTime(12, 0).atOffset(UTC));
        jdbcTemplate.update(
            "INSERT INTO core_execution_profile (executable_id, estimated_minutes) VALUES (?, ?)",
            id, estimatedMinutes);
        return id;
    }

    /**
     * A block the user owns: born through the ordinary ingestion of an executable (from Notion or the
     * calendar), so it carries no origin and arrives as {@code TODO} — the production shape of «WakeUP».
     */
    private void insertUserBlock(String name, OffsetDateTime start, OffsetDateTime end) {
        jdbcTemplate.update("""
            INSERT INTO core_executable (id, user_id, name, type, status, start_time, end_time)
            VALUES (?, ?, ?, 'TIME_BLOCK', 'TODO', ?, ?)
            """, java.util.UUID.randomUUID(), USER, name, start, end);
    }

    /** The windows the planner persisted for the day, as intervals that can be asked about overlap. */
    private List<OccupiedInterval> plannerBlockWindows() {
        return jdbcTemplate.query(
            "SELECT date_start, date_end FROM planner_blocks WHERE origin = 'PLANNER' AND status = 'PLANNED'",
            (rs, rowNum) -> new OccupiedInterval(null,
                rs.getObject("date_start", OffsetDateTime.class),
                rs.getObject("date_end", OffsetDateTime.class), false));
    }

    /** The persisted windows in a stable order, so two runs can be compared as whole days. */
    private List<OccupiedInterval> sortedPlannerBlockWindows() {
        return plannerBlockWindows().stream()
            .sorted(java.util.Comparator.comparing(OccupiedInterval::start)
                .thenComparing(OccupiedInterval::end))
            .toList();
    }

    private void insertAgendaEvent(OffsetDateTime start, OffsetDateTime end) {
        jdbcTemplate.update("""
            INSERT INTO core_executable (id, user_id, name, type, status, start_time, end_time)
            VALUES (?, ?, 'Meeting', 'AGENDA', 'TODO', ?, ?)
            """, java.util.UUID.randomUUID(), USER, start, end);
    }

    private java.util.UUID insertCycle() {
        java.util.UUID id = java.util.UUID.randomUUID();
        jdbcTemplate.update("""
            INSERT INTO core_cycle (id, user_id, name, type, status, start_date, end_date)
            VALUES (?, ?, 'MCI', 'MCI', 'ACTIVE', ?, ?)
            """, id, USER, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31));
        return id;
    }

    private java.util.UUID insertLeadMeasure(String name, java.util.UUID cycleId, double priority) {
        java.util.UUID id = java.util.UUID.randomUUID();
        jdbcTemplate.update("""
            INSERT INTO core_executable (id, user_id, cycle_id, name, type, status, priority_score)
            VALUES (?, ?, ?, ?, 'LEAD_MEASURE', 'TODO', ?)
            """, id, USER, cycleId, name, priority);
        jdbcTemplate.update(
            "INSERT INTO core_execution_profile (executable_id, estimated_minutes) VALUES (?, 30)", id);
        return id;
    }

    /** A controllable in-process stand-in for the real LLM: no network, fully deterministic. */
    static class StubGateway implements LlmGateway {
        private volatile Function<LlmPrompt, String> responder = prompt -> "{\"decisions\":[]}";

        void respondWith(Function<LlmPrompt, String> responder) {
            this.responder = responder;
        }

        void reset() {
            this.responder = prompt -> "{\"decisions\":[]}";
        }

        @Override
        public String complete(LlmPrompt prompt) {
            return responder.apply(prompt);
        }
    }

    @TestConfiguration
    static class StubGatewayConfig {
        @Bean
        StubGateway llmGateway() {
            return new StubGateway();
        }
    }
}
