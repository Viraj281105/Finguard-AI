# ADR-006 — Identifier, Timestamp Conventions, and Zero-Downtime Schema Hardening

* **Status:** Accepted (2026-11-01)
* **Deciders:** FinGuard-AI Architecture & Data Engineering
* **Target Stage:** Stage 1 (S1-07)
* **Cross-References:** [08-implementation-roadmap.md §S1-07](08-implementation-roadmap.md#s1-07--schema-hardening--p2--2-d), [11-architecture-decision-records.md §ADR-006](11-architecture-decision-records.md#adr-006--identifier-and-timestamp-conventions-legacy-preserved-new-tables-modern), [09-testing-and-acceptance-criteria.md §6](09-testing-and-acceptance-criteria.md#6-rolling-deployment-safe-schema-checklist)

---

## 1. Context

FinGuard-AI's historical database schema (V1–V5) originated from an initial ORM auto-generation setup:
1. Primary keys and foreign keys were defined as `VARCHAR(255)` UUID strings.
2. Timestamps were stored as timezone-less `TIMESTAMP` columns rather than `TIMESTAMPTZ`.
3. Financial constraints on core ledger tables (such as `transactions.amount > 0`) were enforced solely in application validation code rather than at the database catalog level.
4. Schema updates on large tables in production risk table lock contention if constraints or indexes scan millions of rows under exclusive locks.

---

## 2. Decision

We establish formal conventions and a zero-downtime schema evolution policy:

### A. Identifier and Timestamp Conventions
* **Legacy Preservation:** Existing primary key and foreign key columns (`VARCHAR(255)`) and timestamp columns (`TIMESTAMP`) remain untouched to eliminate high-risk migration rewrites on production tables.
* **Modern Standard for New Tables:** All tables created from Stage 1 onward (`event_outbox`, `processed_event`, `audit_log`, `idempotency_keys`) standardize on:
  - Identifiers: UUID strings (`VARCHAR(36)`) or native `UUID`.
  - Timestamps: UTC timestamps with timezone (`TIMESTAMPTZ NOT NULL DEFAULT now()`).

### B. Zero-Downtime Schema Hardening (Two-Phase Constraints)
* When adding constraints to existing high-volume tables (e.g. `transactions` in `V12__transactions_amount_check.sql`):
  1. Add the constraint with `NOT VALID`:
     ```sql
     ALTER TABLE transactions
         ADD CONSTRAINT ck_transactions_positive_amount
         CHECK (amount > 0)
         NOT VALID;
     ```
     This takes only an instantaneous catalog lock (milliseconds) without scanning existing rows, and immediately begins enforcing the check on new `INSERT` and `UPDATE` statements.
  2. Validate the constraint in phase two:
     ```sql
     ALTER TABLE transactions
         VALIDATE CONSTRAINT ck_transactions_positive_amount;
     ```
     This acquires a `SHARE UPDATE EXCLUSIVE` lock, scanning historical rows while permitting concurrent `SELECT`, `INSERT`, `UPDATE`, and `DELETE` queries to proceed without blocking traffic.

### C. Expand/Contract Migration Checklist
1. **Expand-First:** New columns are added as nullable or with default values. Never drop or rename columns in the same release as application consumers.
2. **Migration Linting:** Prohibit single-step `ALTER TABLE ... ADD COLUMN ... NOT NULL` without a default value on populated tables.
3. **Reversibility:** Every migration file must include a header documenting the rollback/recovery SQL statement.

---

## 3. Consequences & Trade-offs

* **Integrity:** PostgreSQL guarantees that non-positive transaction amounts (`amount <= 0`) are physically rejected by the storage engine, preventing corrupted balances or accounting inconsistencies.
* **Concurrency:** Adding constraints to tables with millions of rows incurs sub-second lock times (`< 1 s`), preserving API availability during rolling deployments.
* **Consistency:** Avoided invasive table rewrites of historical tables while strictly standardizing modern data types for all subsequent architectural components.
