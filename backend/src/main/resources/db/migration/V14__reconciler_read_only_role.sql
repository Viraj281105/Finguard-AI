-- V14__reconciler_read_only_role.sql
-- Stage 2 / S2-02: the independent reconciler reads the ledger through its own role (ADR-021). Expand-only change.
-- The role is created without LOGIN; a deployment that runs the reconciler adds LOGIN and a password, which never
-- appear in migrations (docs/runbooks/reconciliation.md).
-- Recovery / rollback: DROP POLICY reconciler_read on the three tables below, then
--   DROP OWNED BY finguard_reconciler; DROP ROLE finguard_reconciler;

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'finguard_reconciler') THEN
        CREATE ROLE finguard_reconciler WITH NOLOGIN NOSUPERUSER NOBYPASSRLS;
    END IF;
END $$;

GRANT USAGE ON SCHEMA public, analytics TO finguard_reconciler;
GRANT SELECT ON transactions, upload_jobs, event_outbox, analytics.monthly_summary TO finguard_reconciler;

-- Row-level security would hide every row. These policies let this one role read all tenants, and do nothing for writes.
-- They test current_user rather than naming the role in TO, so that restoring a dump into a cluster without the role
-- still works.
CREATE POLICY reconciler_read ON transactions FOR SELECT USING (current_user = 'finguard_reconciler');
CREATE POLICY reconciler_read ON upload_jobs FOR SELECT USING (current_user = 'finguard_reconciler');
CREATE POLICY reconciler_read ON analytics.monthly_summary FOR SELECT USING (current_user = 'finguard_reconciler');
