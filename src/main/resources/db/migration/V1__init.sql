-- V1: Complete DDL for Testcontainers integration tests (ERD v2.0.0, S0-07).
-- Consolidated mirror of supabase/migrations/20260704120000–120600.
-- Flyway runs this ONLY in the integration-test profile (ephemeral Testcontainers DB).
-- The real Compose DB uses the individual Supabase migrations instead.
--
-- SYNC RULE: every change to a supabase/migrations/*.sql file MUST be reflected here.
-- See S0-07 (issue #29) for the rationale behind this dual-track schema strategy.

CREATE EXTENSION IF NOT EXISTS vector;

-- ─── Users ───────────────────────────────────────────────────────────────────

CREATE TABLE sys_user (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email          TEXT NOT NULL UNIQUE,
    password_hash  TEXT NOT NULL,
    role           TEXT NOT NULL DEFAULT 'USER'
                       CHECK (role IN ('ADMIN', 'USER')),
    status         TEXT NOT NULL DEFAULT 'ACTIVE'
                       CHECK (status IN ('ACTIVE', 'INACTIVE')),
    timezone       TEXT NOT NULL DEFAULT 'America/Bogota',
    settings       JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE sync_credential (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id        UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    provider       TEXT NOT NULL CHECK (provider IN ('NOTION', 'APPLE', 'N8N')),
    access_token   TEXT,
    refresh_token  TEXT,
    expires_at     TIMESTAMPTZ,
    -- Mirrors HyperBrain-Infra migration 20260706150000 (S0-07): idempotent token upsert (HU-10).
    UNIQUE (user_id, provider)
);

CREATE INDEX idx_sync_credential_user ON sync_credential (user_id);

-- ─── Core ────────────────────────────────────────────────────────────────────

-- Mirrors HyperBrain-Infra/supabase/migrations/20260708190000_adr015_cycle_unifies_project.sql
-- ADR-015: CORE_PROJECT is absorbed into CORE_CYCLE (type = PROJECT); the entity no longer exists.

CREATE TABLE core_cycle (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id          UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    -- ADR-015: free-form self-nesting models the GTD horizon ladder; parent type is not constrained
    parent_cycle_id  UUID REFERENCES core_cycle (id) ON DELETE SET NULL,
    name             TEXT NOT NULL,
    start_date       DATE,
    end_date         DATE,
    -- ADR-015: type absorbs the former CORE_PROJECT (PROJECT) and horizon levels (GOAL, OBJECTIVE)
    type             TEXT NOT NULL
                         CHECK (type IN ('MCI', 'GOAL', 'OBJECTIVE', 'PROJECT', 'PHASE', 'ROUTINE',
                                         'AREA', 'VISION')),
    status           TEXT NOT NULL DEFAULT 'ACTIVE'
                         CHECK (status IN ('ACTIVE', 'COMPLETED', 'PAUSED', 'ABANDONED')),
    woop_obstacle    TEXT,
    woop_plan        TEXT,
    -- Mirrors HyperBrain-Infra (ADR-029 v2.1.0, docs#80): the commitment's "why", fed to the
    -- agenda LLM as prompt context. Closes the ERD<->DB<->Notion gap (Notion's `Description`
    -- property had no column to sync to).
    description      TEXT,
    metric           TEXT
);

CREATE INDEX idx_core_cycle_user   ON core_cycle (user_id);
CREATE INDEX idx_core_cycle_parent ON core_cycle (parent_cycle_id);

CREATE TABLE core_executable (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id            UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    parent_id          UUID REFERENCES core_executable (id) ON DELETE CASCADE,
    blocked_by         UUID REFERENCES core_executable (id) ON DELETE SET NULL,
    cycle_id           UUID REFERENCES core_cycle (id) ON DELETE SET NULL,
    name               TEXT NOT NULL,
    description        TEXT,
    -- Mirrors HyperBrain-Infra: BUYING gathers shopping items in a dedicated Reminders list
    -- (Core → Apple write-back); it is a dateless reminder type, never agenda-scheduled.
    -- ADR-039: TIME_BLOCK — the executable IS the block (Executable absorbs TimeBlock); the
    -- legacy core_time_block table below is frozen history.
    type               TEXT NOT NULL
                           CHECK (type IN ('TASK', 'HABIT', 'LEAD_MEASURE',
                                           'ACTIVITY', 'AGENDA', 'LEARNING_SESSION',
                                           'BUYING', 'TIME_BLOCK', 'TICKET',
                                           -- Mirrors HyperBrain-Infra/supabase/migrations/20261229120000_work_executable_type.sql
                                           'WORK')),
    status             TEXT NOT NULL DEFAULT 'TODO'
                           CHECK (status IN ('TODO', 'IN_PROGRESS', 'DONE',
                                             'FAILED', 'PLANNED', 'WAITING')),
    priority_score     DOUBLE PRECISION
                           CHECK (priority_score IS NULL OR priority_score BETWEEN 0 AND 1),
    urgency_score      DOUBLE PRECISION,
    -- Mirrors HyperBrain-Infra: SYSTEM-owned recompute clock of the Prioritizer (#66a). Stamped
    -- whenever priority_score/urgency_score are (re)computed; nullable, no default (an executable
    -- that has never been scored has no clock).
    priority_computed_at TIMESTAMPTZ,
    effort_score       DOUBLE PRECISION
                           CHECK (effort_score IS NULL OR effort_score BETWEEN 0 AND 5),
    is_important       BOOLEAN NOT NULL DEFAULT false,
    frequency          DOUBLE PRECISION,
    -- FK to lrn_topic added after that table exists (ADR-012 D4, Notion Tasks parity)
    learning_topic_id  UUID,
    estimated_cost     NUMERIC(19, 4),
    current_streak     INTEGER NOT NULL DEFAULT 0,
    best_streak        INTEGER NOT NULL DEFAULT 0,
    last_completed_at  TIMESTAMPTZ,
    start_time         TIMESTAMPTZ,
    end_time           TIMESTAMPTZ,
    source_calendar    TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Mirrors HyperBrain-Infra/supabase/migrations/20261213120000_notion_plan2027_schema_alignment.sql
    is_blocked         BOOLEAN NOT NULL DEFAULT false,
    finished_on        DATE,
    ticket_ref         TEXT,
    keep               BOOLEAN NOT NULL DEFAULT false
);

CREATE INDEX idx_core_executable_user    ON core_executable (user_id);
CREATE INDEX idx_core_executable_parent  ON core_executable (parent_id);
CREATE INDEX idx_core_executable_cycle   ON core_executable (cycle_id);
CREATE INDEX idx_core_executable_status  ON core_executable (status);

CREATE TABLE core_execution_profile (
    executable_id      UUID PRIMARY KEY REFERENCES core_executable (id) ON DELETE CASCADE,
    estimated_minutes  INTEGER,
    energy_drain       INTEGER CHECK (energy_drain IS NULL OR energy_drain BETWEEN 1 AND 5),
    mental_load        INTEGER CHECK (mental_load IS NULL OR mental_load BETWEEN 1 AND 5),
    -- Mirrors HyperBrain-Infra impact scale reconciliation (ordinal 1–5, Notion 5-level select)
    impact             INTEGER CHECK (impact IS NULL OR impact BETWEEN 1 AND 5),
    context_location   TEXT    CHECK (context_location IS NULL OR
                                      context_location IN ('CASA', 'OFICINA', 'RECADOS', 'ANY'))
);

-- Mirrors HyperBrain-Infra/supabase/migrations/20260708180000_planner_time_blocks.sql (ADR-013)
CREATE TABLE core_time_block (
    id                       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    executable_id            UUID NOT NULL REFERENCES core_executable (id) ON DELETE CASCADE,
    date_start               TIMESTAMPTZ NOT NULL,
    date_end                 TIMESTAMPTZ,
    actual_duration_minutes  INTEGER,
    status                   TEXT NOT NULL DEFAULT 'PLANNED'
                                 CHECK (status IN ('PLANNED', 'ACTIVE', 'SETTLED', 'EXPIRED')),
    origin                   TEXT NOT NULL DEFAULT 'PLANNER'
                                 CHECK (origin IN ('PLANNER', 'FOCUS', 'USER')),
    planned_minutes          INTEGER,
    -- Mirrors HyperBrain-Infra (HU-01b): the readable placement reason of a PLANNER block, carried
    -- to the morning write-back so each iOS reminder explains why the block is there (legibilidad).
    reason                   TEXT,
    -- Mirrors HyperBrain-Infra (ADR-027 D1): the themed container's name, generated by the LLM
    -- (ADR-029). Nullable: the deterministic floor may leave the theme derived.
    theme                    TEXT,
    settled_at               TIMESTAMPTZ,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_core_time_block_executable ON core_time_block (executable_id);
CREATE INDEX idx_core_time_block_open
    ON core_time_block (status, date_end)
    WHERE status IN ('PLANNED', 'ACTIVE');

-- Mirrors HyperBrain-Infra/supabase/migrations/20260725120000_adr027_grouped_time_block_member.sql
-- (ADR-027 D2/D5): the block is a themed TIME CONTAINER referencing N executables. block_date and
-- block_status are DERIVED, trigger-owned copies of the parent block — the core never writes them;
-- they exist only so the D5 invariant ("<= 1 block per executable per day") can be enforced by a
-- real unique index (PostgreSQL cannot index across a join, and `AT TIME ZONE <tz>` is STABLE, not
-- IMMUTABLE, so a GENERATED column is impossible). The index is PARTIAL over live blocks: an
-- EXPIRED block is out of the plan, so a same-day replan may legitimately re-place its executable.
CREATE TABLE core_time_block_member (
    block_id        UUID    NOT NULL REFERENCES core_time_block (id) ON DELETE CASCADE,
    executable_id   UUID    NOT NULL REFERENCES core_executable (id) ON DELETE CASCADE,
    planned_minutes INTEGER NOT NULL CHECK (planned_minutes >= 0),
    ord             INTEGER NOT NULL CHECK (ord >= 0),
    block_date      DATE    NOT NULL,
    block_status    TEXT    NOT NULL
                        CHECK (block_status IN ('PLANNED', 'ACTIVE', 'SETTLED', 'EXPIRED')),
    PRIMARY KEY (block_id, executable_id)
);

CREATE OR REPLACE FUNCTION core_time_block_member_derive()
    RETURNS TRIGGER
    LANGUAGE plpgsql
AS $$
DECLARE
    v_date_start TIMESTAMPTZ;
    v_status     TEXT;
    v_timezone   TEXT;
BEGIN
    SELECT b.date_start, b.status
      INTO v_date_start, v_status
      FROM core_time_block b
     WHERE b.id = NEW.block_id;

    IF v_date_start IS NULL THEN
        RAISE EXCEPTION 'core_time_block_member: block % has no date_start', NEW.block_id;
    END IF;

    SELECT COALESCE(u.timezone, 'America/Bogota')
      INTO v_timezone
      FROM core_executable e
      JOIN sys_user u ON u.id = e.user_id
     WHERE e.id = NEW.executable_id;

    NEW.block_date   := (v_date_start AT TIME ZONE COALESCE(v_timezone, 'America/Bogota'))::date;
    NEW.block_status := v_status;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_core_time_block_member_derive
    BEFORE INSERT OR UPDATE OF block_id, executable_id
    ON core_time_block_member
    FOR EACH ROW
EXECUTE FUNCTION core_time_block_member_derive();

CREATE OR REPLACE FUNCTION core_time_block_propagate_to_members()
    RETURNS TRIGGER
    LANGUAGE plpgsql
AS $$
BEGIN
    UPDATE core_time_block_member m
       SET block_status = NEW.status,
           block_date   = (NEW.date_start AT TIME ZONE COALESCE(u.timezone, 'America/Bogota'))::date
      FROM core_executable e
      JOIN sys_user u ON u.id = e.user_id
     WHERE m.block_id = NEW.id
       AND e.id = m.executable_id;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_core_time_block_propagate_members
    AFTER UPDATE OF date_start, status
    ON core_time_block
    FOR EACH ROW
    WHEN (OLD.date_start IS DISTINCT FROM NEW.date_start
          OR OLD.status IS DISTINCT FROM NEW.status)
EXECUTE FUNCTION core_time_block_propagate_to_members();

CREATE UNIQUE INDEX uq_core_time_block_member_executable_day
    ON core_time_block_member (executable_id, block_date)
    WHERE block_status IN ('PLANNED', 'ACTIVE', 'SETTLED');

-- Mirrors HyperBrain-Infra/supabase/migrations/20260708180000_planner_time_blocks.sql (ADR-013):
-- SYSTEM-owned focus & progress accounting on core_executable. The FK to core_time_block must be
-- added after that table exists.
ALTER TABLE core_executable
    ADD COLUMN progress             DOUBLE PRECISION
        CHECK (progress IS NULL OR progress BETWEEN 0 AND 1),
    ADD COLUMN system_generated     BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN pending_reestimation BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN imputed_time_block_id UUID REFERENCES core_time_block (id) ON DELETE SET NULL;

CREATE INDEX idx_core_executable_imputed_block
    ON core_executable (imputed_time_block_id);

-- Mirrors HyperBrain-Infra migration for ADR-039 (Infra#25): Executable absorbs TimeBlock.
--   * origin: who opened a TIME_BLOCK row (nullable for non-block executables).
--   * actual_duration_minutes: gross executed minutes frozen on block settlement (DR-08).
--   * container_block_id (Option B): monovalent containment — a member points at the TIME_BLOCK
--     that holds it; ON DELETE SET NULL de-contains, never deletes the member.
--   * container_planned_minutes / container_ord: the member's quota and order inside the
--     container; NEVER merged with core_execution_profile.estimated_minutes.
--   * imputed_block_id: additive successor of imputed_time_block_id (frozen for history) — the
--     TIME_BLOCK executable a completed subtask was imputed to.
ALTER TABLE core_executable
    ADD COLUMN origin TEXT
        CHECK (origin IS NULL OR origin IN ('PLANNER', 'FOCUS', 'USER')),
    ADD COLUMN actual_duration_minutes INTEGER,
    ADD COLUMN container_block_id UUID REFERENCES core_executable (id) ON DELETE SET NULL,
    ADD COLUMN container_planned_minutes INTEGER,
    ADD COLUMN container_ord INTEGER,
    ADD COLUMN imputed_block_id UUID REFERENCES core_executable (id) ON DELETE SET NULL;

CREATE INDEX idx_core_executable_container ON core_executable (container_block_id);
CREATE INDEX idx_core_executable_imputed_exec ON core_executable (imputed_block_id);

-- Mirrors HyperBrain-Infra migration for ADR-040 D14 (the single schema change of that ADR):
-- the template slot a TIME_BLOCK realises. Additive and nullable — empty for every block that does
-- not come from the template (a USER block, a block born in Notion or in the calendar).
--
-- It exists because the hours stop identifying a block the moment a hard commitment displaces it off
-- its original band: the slot still says WHICH window of the day it is. Derived from the template in
-- sys_user.settings.planner_constants and NEVER from the block's name, its user or its membership —
-- if it depended on the name, the calendar event would duplicate every time the LLM did its job well
-- (the #15 bug). Read by the identity reconciliation (D7) and by the recurrence clone (D12).
ALTER TABLE core_executable
    ADD COLUMN template_slot_id TEXT;

-- Partial: only planner-authored blocks ever carry a slot, and the two readers both look a slot up
-- within one user's day.
CREATE INDEX idx_core_executable_template_slot
    ON core_executable (user_id, template_slot_id)
    WHERE type = 'TIME_BLOCK' AND template_slot_id IS NOT NULL;

-- Expiry sweep support (DR-08 over the executable model): open TIME_BLOCK rows by end_time.
CREATE INDEX idx_core_executable_open_blocks
    ON core_executable (end_time)
    WHERE type = 'TIME_BLOCK' AND status IN ('PLANNED', 'IN_PROGRESS');

-- ─── Finance ─────────────────────────────────────────────────────────────────

CREATE TABLE fin_account (
    id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id   UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    name      TEXT NOT NULL,
    type      TEXT NOT NULL CHECK (type IN ('ASSET', 'LIABILITY')),
    balance   NUMERIC(19, 4) NOT NULL DEFAULT 0,
    currency  TEXT NOT NULL DEFAULT 'COP'
);

CREATE INDEX idx_fin_account_user ON fin_account (user_id);

CREATE TABLE fin_category (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id    UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    parent_id  UUID REFERENCES fin_category (id) ON DELETE SET NULL,
    name       TEXT NOT NULL,
    flow_type  TEXT NOT NULL CHECK (flow_type IN ('INCOME', 'EXPENSE'))
);

CREATE INDEX idx_fin_category_user   ON fin_category (user_id);
CREATE INDEX idx_fin_category_parent ON fin_category (parent_id);

CREATE TABLE fin_budget_template (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id       UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    category_id   UUID NOT NULL REFERENCES fin_category (id) ON DELETE CASCADE,
    name          TEXT NOT NULL,
    period        TEXT NOT NULL CHECK (period IN ('WEEKLY', 'BIWEEKLY', 'MONTHLY', 'CUSTOM')),
    limit_amount  NUMERIC(19, 4) NOT NULL,
    carry_policy  TEXT NOT NULL DEFAULT 'RESET'
                      CHECK (carry_policy IN ('ROLLOVER', 'RESET')),
    active        BOOLEAN NOT NULL DEFAULT true
);

CREATE INDEX idx_fin_budget_template_user     ON fin_budget_template (user_id);
CREATE INDEX idx_fin_budget_template_category ON fin_budget_template (category_id);

CREATE TABLE fin_budget (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id       UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    category_id   UUID NOT NULL REFERENCES fin_category (id) ON DELETE CASCADE,
    template_id   UUID REFERENCES fin_budget_template (id) ON DELETE SET NULL,
    name          TEXT NOT NULL,
    start_date    DATE NOT NULL,
    end_date      DATE NOT NULL,
    limit_amount  NUMERIC(19, 4) NOT NULL,
    carry_policy  TEXT NOT NULL DEFAULT 'RESET'
                      CHECK (carry_policy IN ('ROLLOVER', 'RESET')),
    exceeded      BOOLEAN NOT NULL DEFAULT false
);

CREATE INDEX idx_fin_budget_user     ON fin_budget (user_id);
CREATE INDEX idx_fin_budget_category ON fin_budget (category_id);
CREATE INDEX idx_fin_budget_template ON fin_budget (template_id);

CREATE TABLE fin_goal (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    cycle_id            UUID REFERENCES core_cycle (id) ON DELETE SET NULL,
    name                TEXT NOT NULL,
    goal_type           TEXT NOT NULL DEFAULT 'STANDARD'
                            CHECK (goal_type IN ('STANDARD', 'GENERAL_POOL')),
    target_amount       NUMERIC(19, 4),
    accumulated_amount  NUMERIC(19, 4) NOT NULL DEFAULT 0,
    status              TEXT NOT NULL DEFAULT 'SAVING'
                            CHECK (status IN ('SAVING', 'FUNDED', 'COMPLETED')),
    target_date         DATE
);

CREATE INDEX idx_fin_goal_user    ON fin_goal (user_id);
CREATE INDEX idx_fin_goal_cycle   ON fin_goal (cycle_id);

CREATE TABLE fin_transaction (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    executable_id           UUID REFERENCES core_executable (id) ON DELETE SET NULL,
    origin_account_id       UUID REFERENCES fin_account (id) ON DELETE SET NULL,
    destination_account_id  UUID REFERENCES fin_account (id) ON DELETE SET NULL,
    category_id             UUID REFERENCES fin_category (id) ON DELETE SET NULL,
    cycle_id                UUID REFERENCES core_cycle (id) ON DELETE SET NULL,
    goal_id                 UUID REFERENCES fin_goal (id) ON DELETE SET NULL,
    amount                  NUMERIC(19, 4) NOT NULL,
    currency                TEXT NOT NULL DEFAULT 'COP',
    description             TEXT,
    type                    TEXT NOT NULL CHECK (type IN ('INCOME', 'EXPENSE', 'TRANSFER')),
    status                  TEXT NOT NULL DEFAULT 'COMPLETED'
                                CHECK (status IN ('PLANNED', 'PENDING', 'COMPLETED')),
    occurred_at             TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_fin_transaction_origin      ON fin_transaction (origin_account_id);
CREATE INDEX idx_fin_transaction_destination ON fin_transaction (destination_account_id);
CREATE INDEX idx_fin_transaction_category    ON fin_transaction (category_id);
CREATE INDEX idx_fin_transaction_cycle       ON fin_transaction (cycle_id);
CREATE INDEX idx_fin_transaction_goal        ON fin_transaction (goal_id);
CREATE INDEX idx_fin_transaction_executable  ON fin_transaction (executable_id);
CREATE INDEX idx_fin_transaction_occurred    ON fin_transaction (occurred_at);

CREATE TABLE fin_networth_snapshot (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id            UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    snapshot_date      DATE NOT NULL,
    total_assets       NUMERIC(19, 4) NOT NULL,
    total_liabilities  NUMERIC(19, 4) NOT NULL,
    net_worth          NUMERIC(19, 4) NOT NULL,
    UNIQUE (user_id, snapshot_date)
);

CREATE INDEX idx_fin_networth_snapshot_user ON fin_networth_snapshot (user_id);

-- ─── Learning ────────────────────────────────────────────────────────────────

CREATE TABLE lrn_topic (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id           UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    name              TEXT NOT NULL,
    description       TEXT,
    status            TEXT NOT NULL DEFAULT 'ACTIVE'
                          CHECK (status IN ('ACTIVE', 'MASTERED', 'ARCHIVED')),
    current_score     INTEGER CHECK (current_score IS NULL OR current_score BETWEEN 0 AND 100),
    stability         DOUBLE PRECISION,
    difficulty        DOUBLE PRECISION,
    last_review_at    TIMESTAMPTZ,
    next_review_date  TIMESTAMPTZ
);

CREATE INDEX idx_lrn_topic_user        ON lrn_topic (user_id);
CREATE INDEX idx_lrn_topic_next_review ON lrn_topic (next_review_date);

-- ADR-012 D4: deferred FK — core_executable is created before lrn_topic in this consolidated DDL
ALTER TABLE core_executable
    ADD CONSTRAINT fk_core_executable_learning_topic
        FOREIGN KEY (learning_topic_id) REFERENCES lrn_topic (id) ON DELETE SET NULL;

CREATE INDEX idx_core_executable_learning ON core_executable (learning_topic_id);

CREATE TABLE lrn_assessment (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    topic_id            UUID NOT NULL REFERENCES lrn_topic (id) ON DELETE CASCADE,
    executable_id       UUID REFERENCES core_executable (id) ON DELETE SET NULL,
    score_internals     INTEGER CHECK (score_internals IS NULL OR score_internals BETWEEN 0 AND 100),
    score_architecture  INTEGER CHECK (score_architecture IS NULL OR score_architecture BETWEEN 0 AND 100),
    score_production    INTEGER CHECK (score_production IS NULL OR score_production BETWEEN 0 AND 100),
    score_seniority     INTEGER CHECK (score_seniority IS NULL OR score_seniority BETWEEN 0 AND 100),
    score_general       INTEGER CHECK (score_general IS NULL OR score_general BETWEEN 0 AND 100),
    identified_gaps     TEXT,
    recommended_prompt  TEXT CHECK (recommended_prompt IS NULL OR
                                    recommended_prompt IN ('A', 'B', 'C', 'D', 'E')),
    assessed_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_lrn_assessment_topic      ON lrn_assessment (topic_id);
CREATE INDEX idx_lrn_assessment_executable ON lrn_assessment (executable_id);

-- ─── Telemetry & Brain ───────────────────────────────────────────────────────

CREATE TABLE tel_sleep_record (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id           UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    start_time        TIMESTAMPTZ NOT NULL,
    end_time          TIMESTAMPTZ,
    duration_minutes  INTEGER,
    sleep_score       INTEGER,
    stages            JSONB,
    collected_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_tel_sleep_record_user ON tel_sleep_record (user_id);

CREATE TABLE tel_activity_stream (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id           UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    app_name          TEXT,
    window_title      TEXT,
    start_time        TIMESTAMPTZ NOT NULL,
    duration_seconds  INTEGER,
    is_afk            BOOLEAN NOT NULL DEFAULT false
);

CREATE INDEX idx_tel_activity_stream_user ON tel_activity_stream (user_id);

CREATE TABLE brain_idea (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id          UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    title            TEXT,
    content          TEXT,
    idea_type        TEXT NOT NULL DEFAULT 'CAPTURE'
                         CHECK (idea_type IN ('CAPTURE', 'REFLECTION')),
    status           TEXT NOT NULL DEFAULT 'RAW'
                         CHECK (status IN ('RAW', 'REFINING', 'SOMEDAY',
                                           'REFERENCE', 'ARCHIVED', 'CONVERTED')),
    converted_to_id  UUID REFERENCES core_executable (id) ON DELETE SET NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_brain_idea_user      ON brain_idea (user_id);
CREATE INDEX idx_brain_idea_converted ON brain_idea (converted_to_id);

-- Mirrors HyperBrain-Infra/supabase/migrations/20260723140000_adr016_telemetry_raw_first.sql (S0-07).
-- context_event is the raw-first landing zone (ADR-016 #59): the TelemetryConsumer inserts every
-- TelemetryEnvelope here BEFORE any interpretation, so ingestion never fails on payload format.
--   * dedup_key: semantic idempotency key (provider + external id, or a content hash of the payload).
--     Uniqueness is enforced by a PARTIAL index over the non-null values so legacy rows are exempt.
--   * schema_version: version of the provider payload format (tolerant reader in the normalizer).
--   * ingested_at: when the Core landed the row (distinct from occurred_at); drives the retention sweep.
--   * normalization_status: PENDING on insert; the normalizer sets NORMALIZED / ERROR; an envelope with
--     no matching (provider, event_type) strategy is SKIPPED (stays raw, never DLQ'd).
CREATE TABLE context_event (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id              UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    source               TEXT NOT NULL CHECK (source IN ('MANUAL', 'SYSTEM', 'INTEGRATION')),
    provider             TEXT,
    event_type           TEXT,
    content              TEXT,
    payload              JSONB,
    occurred_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    dedup_key            TEXT,
    schema_version       TEXT,
    ingested_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    normalization_status TEXT NOT NULL DEFAULT 'PENDING'
                             CHECK (normalization_status IN ('PENDING', 'NORMALIZED', 'SKIPPED', 'ERROR'))
);

CREATE INDEX idx_context_event_user ON context_event (user_id);

-- Semantic dedup: at most one raw row per external fact. Partial over non-null so pre-existing rows
-- (dedup_key IS NULL) never collide.
CREATE UNIQUE INDEX uq_context_event_dedup_key
    ON context_event (dedup_key)
    WHERE dedup_key IS NOT NULL;

-- Reprocessing scan: a new/fixed normalizer re-runs over PENDING/ERROR rows cheaply.
CREATE INDEX idx_context_event_norm_pending
    ON context_event (normalization_status)
    WHERE normalization_status IN ('PENDING', 'ERROR');

-- Retention sweep support: the purge deletes NORMALIZED/SKIPPED rows past the cutoff (ERROR rows are
-- kept for diagnosis). Partial index makes the sweep an index-only scan.
CREATE INDEX idx_context_event_retention
    ON context_event (ingested_at)
    WHERE normalization_status IN ('NORMALIZED', 'SKIPPED');

-- Traceability from the typed sleep record back to the raw envelope (ADR-016). Optional (manual-score
-- markers have no raw origin); FK nulled on the raw row's deletion so retention never cascades here.
-- Added after context_event is created so the FK target exists on a fresh build.
ALTER TABLE tel_sleep_record
    ADD COLUMN context_event_id UUID REFERENCES context_event (id) ON DELETE SET NULL;

-- tel_app_usage: typed Screen Time / DeviceActivity table (ADR-016 v1.3/v1.4). The iOS app aggregates
-- at the edge and sends ONE row per (category, time bucket) — DeviceActivity exposes no window_title,
-- so this is distinct from tel_activity_stream (RescueTime-desktop schema, left untouched).
CREATE TABLE tel_app_usage (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id           UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    bucket_start      TIMESTAMPTZ NOT NULL,
    bucket_end        TIMESTAMPTZ NOT NULL,
    category          TEXT NOT NULL,          -- DeviceActivity ActivityCategory token (open set)
    duration_seconds  INTEGER NOT NULL,
    pickups           INTEGER,                -- nullable: not every provider reports pickups
    context_event_id  UUID REFERENCES context_event (id) ON DELETE SET NULL,
    collected_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Read pattern: "recent usage for a user, newest first" (engine/read-model windows).
CREATE INDEX idx_tel_app_usage_user_bucket
    ON tel_app_usage (user_id, bucket_start DESC);

-- embedding dimension: 768 (nomic-embed-text via local Ollama-MLX, ADR-005).
-- Changing the model requires adjusting vector(N) and rebuilding the HNSW index.
CREATE TABLE rag_embedding (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id      UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    source_type  TEXT NOT NULL CHECK (source_type IN ('BRAIN_IDEA', 'INTERACTION', 'REFLECTION')),
    source_id    UUID,
    content      TEXT,
    embedding    vector(768),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_rag_embedding_user   ON rag_embedding (user_id);
CREATE INDEX idx_rag_embedding_source ON rag_embedding (source_type, source_id);
CREATE INDEX idx_rag_embedding_hnsw
    ON rag_embedding USING hnsw (embedding vector_cosine_ops);

-- ─── Sync & Event Pipeline ───────────────────────────────────────────────────

CREATE TABLE sync_mappings (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    local_id            UUID NOT NULL,
    external_system     TEXT NOT NULL CHECK (external_system IN ('NOTION', 'APPLE')),
    external_id         TEXT NOT NULL,
    last_known_checksum TEXT,
    sync_status         TEXT,
    last_synced_at      TIMESTAMPTZ,
    UNIQUE (external_system, external_id)
);

CREATE INDEX idx_sync_mappings_user  ON sync_mappings (user_id);
CREATE INDEX idx_sync_mappings_local ON sync_mappings (local_id);

CREATE TABLE outbox_events (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    aggregate_type  TEXT NOT NULL,
    aggregate_id    TEXT NOT NULL,
    event_type      TEXT NOT NULL,
    payload         JSONB NOT NULL,
    processed       BOOLEAN NOT NULL DEFAULT false,
    processed_at    TIMESTAMPTZ,
    source_system   TEXT,
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_outbox_events_unprocessed
    ON outbox_events (occurred_at)
    WHERE processed = false;

CREATE TABLE processed_message (
    message_id    TEXT PRIMARY KEY,
    event_type    TEXT,
    processed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Single-owner agenda materialization idempotency (HU-01c H2). The AgendaJobConsumer claims a
-- (user_id, agenda_date, input_hash) slot before generating so an at-least-once SQS redelivery — or
-- a redundant replan from an identical state — is a no-op, while a replan whose input moved gets a
-- fresh hash and materializes. input_hash is a stable digest of the generator input (see
-- AgendaInputHasher): no wall clock enters it beyond the minute-quantized planning frontier.
-- Mirrors HyperBrain-Infra/supabase/migrations/<pending>_planner_agenda_materialization.sql (S0-07).
CREATE TABLE planner_agenda_materialization (
    user_id          UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    agenda_date      DATE NOT NULL,
    input_hash       TEXT NOT NULL,
    status           TEXT NOT NULL DEFAULT 'MATERIALIZED'
                         CHECK (status IN ('MATERIALIZED', 'DEGRADED')),
    materialized_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, agenda_date, input_hash)
);

CREATE INDEX idx_planner_agenda_materialization_day
    ON planner_agenda_materialization (user_id, agenda_date);

-- Narrow persisted projection of DailyAdherenceReport that DailyAdherenceRollupService upserts after
-- logging (ADR-025 D4): single-sources the adherence formula of AdherenceCalculator for the iOS
-- Scoreboard (read through the api.v_daily_adherence view), instead of reimplementing it in SQL. An
-- acotada, additive amendment to the raw-first telemetry of ADR-016 (the log stays; this is not the
-- full #59 stack). Columns map the record's persisted measures 1:1; `zone` is NOT stored (only used
-- upstream to derive the local day; the user's timezone lives in sys_user.timezone) and
-- materialized_at is set by the DB. ritual_completed is the record's boxed Boolean (partial proxy for
-- the ADR-018 ritual) and the one nullable measure column. The core owns this table via JDBC — the
-- api.* views of the same Infra migration are consumed by the iOS app, never the core, so they are
-- deliberately NOT mirrored here (S0-07: mirror only what the core reads/writes via JDBC).
-- Mirrors HyperBrain-Infra/supabase/migrations/20260723120000_read_model_surface.sql
CREATE TABLE plnr_daily_rollup (
    user_id           UUID             NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    agenda_date       DATE             NOT NULL,
    blocks_planned    INTEGER          NOT NULL,
    blocks_executed   INTEGER          NOT NULL,
    adherence         DOUBLE PRECISION NOT NULL,
    wig_hit           BOOLEAN          NOT NULL,
    ritual_completed  BOOLEAN,
    replan_count      INTEGER          NOT NULL,
    abandoned         BOOLEAN          NOT NULL,
    materialized_at   TIMESTAMPTZ      NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, agenda_date)
);

-- Correlation log of WriteCommands emitted to apple-commands.fifo (HU-09c, ADR-010).
-- Mirrors HyperBrain-Infra/supabase/migrations/20260706130000_sync_write_commands.sql (S0-07).
CREATE TABLE sync_write_commands (
    command_id    UUID PRIMARY KEY,
    user_id       UUID NOT NULL REFERENCES sys_user (id) ON DELETE CASCADE,
    local_id      UUID NOT NULL,
    command_type  TEXT NOT NULL CHECK (command_type IN ('REMINDER', 'CALENDAR_EVENT')),
    operation     TEXT NOT NULL CHECK (operation IN ('CREATED', 'UPDATED', 'DELETED')),
    entity_id     TEXT,
    payload       JSONB,
    status        TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'APPLIED', 'FAILED')),
    error         TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at   TIMESTAMPTZ
);

CREATE INDEX idx_sync_write_commands_pending
    ON sync_write_commands (created_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_sync_write_commands_local ON sync_write_commands (local_id);
