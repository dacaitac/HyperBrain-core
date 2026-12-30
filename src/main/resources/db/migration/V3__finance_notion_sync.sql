-- Test-only copy of HyperBrain-Infra 20261230120000_finance_notion_sync.sql
ALTER TABLE fin_account
    ALTER COLUMN balance DROP NOT NULL,
    ALTER COLUMN balance DROP DEFAULT,
    ADD COLUMN balance_as_of     DATE,
    ADD COLUMN kind              TEXT CHECK (kind IN ('LIQUIDITY','INVESTMENT','CARD','LOAN','MORTGAGE','OTHER')),
    ADD COLUMN rate_ea           NUMERIC(9,6),
    ADD COLUMN monthly_payment   NUMERIC(19,4),
    ADD COLUMN in_zero_debt_goal BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN in_budget         BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN note              TEXT;

ALTER TABLE fin_category ADD COLUMN panel_group TEXT;

ALTER TABLE fin_transaction
    ADD COLUMN source     TEXT NOT NULL DEFAULT 'NOTION' CHECK (source IN ('NOTION','APP')),
    ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now();

ALTER TABLE fin_budget
    ALTER COLUMN category_id DROP NOT NULL,
    ADD COLUMN panel_group TEXT,
    ADD CONSTRAINT fin_budget_scope CHECK (category_id IS NOT NULL OR panel_group IS NOT NULL);
