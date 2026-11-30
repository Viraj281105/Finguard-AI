-- V13__analytics_monthly_summary.sql
-- Stage 2 / S2-05: derived monthly figures, maintained by the analytics-refresh event consumer (ADR-020).
-- This table is a cache of the ledger: it is never a source of truth and can be rebuilt at any time
-- (docs/runbooks/event-replay.md). Expand-only change.
-- Recovery / rollback: set analytics.refresh.enabled=false, then DROP SCHEMA IF EXISTS analytics CASCADE;

CREATE SCHEMA IF NOT EXISTS analytics;

CREATE TABLE analytics.monthly_summary (
    user_id           varchar(255)  NOT NULL,
    month             char(7)       NOT NULL,
    income            numeric(38,2) NOT NULL,
    gross_expenses    numeric(38,2) NOT NULL,
    refunds           numeric(38,2) NOT NULL,
    expenses          numeric(38,2) NOT NULL,
    net_cash_flow     numeric(38,2) NOT NULL,
    savings_rate      numeric(38,2),
    transaction_count integer       NOT NULL,
    refreshed_at      timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT pk_monthly_summary PRIMARY KEY (user_id, month),
    -- Account deletion removes the derived figures, and a refresh still in flight cannot write them back.
    CONSTRAINT fk_monthly_summary_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT ck_monthly_summary_month CHECK (month ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'),
    CONSTRAINT ck_monthly_summary_count CHECK (transaction_count > 0)
);

-- Row-level security, same pilot policy as the ledger tables (V10; known limits in KI-064).
ALTER TABLE analytics.monthly_summary ENABLE ROW LEVEL SECURITY;
ALTER TABLE analytics.monthly_summary FORCE ROW LEVEL SECURITY;

CREATE POLICY monthly_summary_tenant_isolation ON analytics.monthly_summary
    FOR ALL
    USING (
        current_setting('app.bypass_rls', true) = 'on'
        OR user_id = nullif(current_setting('app.current_user_id', true), '')
    )
    WITH CHECK (
        current_setting('app.bypass_rls', true) = 'on'
        OR user_id = nullif(current_setting('app.current_user_id', true), '')
    );

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'finguard_app') THEN
        GRANT USAGE ON SCHEMA analytics TO finguard_app;
        GRANT SELECT, INSERT, UPDATE, DELETE ON analytics.monthly_summary TO finguard_app;
    END IF;
END $$;
