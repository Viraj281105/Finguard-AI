-- V12__transactions_amount_check.sql
-- Stage 1 / S1-07 — Schema hardening (08 §S1-07, 09 §6)
-- Enforces CHECK (amount > 0) on transactions via two-phase NOT VALID + VALIDATE.
-- Recovery / Rollback: ALTER TABLE transactions DROP CONSTRAINT IF EXISTS ck_transactions_positive_amount;

-- 1. Add constraint as NOT VALID (takes brief catalog lock, no table scan)
ALTER TABLE transactions
    ADD CONSTRAINT ck_transactions_positive_amount
    CHECK (amount > 0)
    NOT VALID;

-- 2. Validate constraint without blocking concurrent DML
ALTER TABLE transactions
    VALIDATE CONSTRAINT ck_transactions_positive_amount;
