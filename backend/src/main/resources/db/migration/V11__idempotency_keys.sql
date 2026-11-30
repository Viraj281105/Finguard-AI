-- V11__idempotency_keys.sql
-- Stage 1 / S1-04 — Idempotency keys and resilience review (04 §3, 08 §S1-04)
-- Provides RFC/Stripe-style Idempotency-Key support for mutating HTTP endpoints.

CREATE TABLE IF NOT EXISTS idempotency_keys (
    id VARCHAR(36) PRIMARY KEY,
    user_id VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    response_status INT,
    response_body TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL DEFAULT (now() + INTERVAL '24 hours'),
    CONSTRAINT uq_idempotency_user_key UNIQUE (user_id, idempotency_key),
    CONSTRAINT ck_idempotency_status CHECK (status IN ('PROCESSING', 'COMPLETED', 'FAILED'))
);

CREATE INDEX IF NOT EXISTS idx_idempotency_expires_at ON idempotency_keys (expires_at);
CREATE INDEX IF NOT EXISTS idx_idempotency_user_key ON idempotency_keys (user_id, idempotency_key);

-- RLS pilot integration (S1-06)
ALTER TABLE idempotency_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE idempotency_keys FORCE ROW LEVEL SECURITY;

CREATE POLICY idempotency_keys_tenant_isolation ON idempotency_keys
    FOR ALL
    USING (
        current_setting('app.bypass_rls', true) = 'on'
        OR (
            current_setting('app.current_user_id', true) IS NOT NULL
            AND current_setting('app.current_user_id', true) <> ''
            AND user_id = current_setting('app.current_user_id', true)
        )
    )
    WITH CHECK (
        current_setting('app.bypass_rls', true) = 'on'
        OR (
            current_setting('app.current_user_id', true) IS NOT NULL
            AND current_setting('app.current_user_id', true) <> ''
            AND user_id = current_setting('app.current_user_id', true)
        )
    );

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = 'finguard_app') THEN
        GRANT ALL PRIVILEGES ON TABLE idempotency_keys TO finguard_app;
    END IF;
END $$;

