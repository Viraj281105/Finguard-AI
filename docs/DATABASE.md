# Database

PostgreSQL 18 (Docker image `postgres:18`; tests use embedded PostgreSQL **18.6.0**). The schema is owned by
Flyway migrations in [`backend/src/main/resources/db/migration`](../backend/src/main/resources/db/migration);
Hibernate only **validates** it (`spring.jpa.hibernate.ddl-auto=validate`), so a schema/entity mismatch stops
the application at startup.

Status of everything below: **Implemented & tested** (migration application, entity validation and legacy-database
adoption are exercised by `BackendApplicationTests` and `LegacyDatabaseAdoptionTest`) unless marked *Planned*.

## Entity relationships

```mermaid
erDiagram
    users ||--o{ transactions : owns
    users ||--o{ investments : owns
    users ||--o{ loans : owns
    users ||--o{ upload_jobs : starts
    users ||--o{ refresh_tokens : owns
    users ||--o{ budgets : owns
    users ||--o{ financial_goals : owns
    financial_goals ||--o{ goal_contributions : tracks
    upload_jobs ||--o{ transactions : produces
    budgets {
        varchar id PK
        varchar user_id FK
        varchar year_month "YYYY-MM"
        varchar category "nullable, expense category"
        numeric amount "positive"
        timestamp created_at
        timestamp updated_at
    }
    financial_goals {
        varchar id PK
        varchar user_id FK
        varchar name
        numeric target_amount "positive"
        numeric current_amount "non-negative"
        date target_date "nullable"
        text description "nullable"
        varchar status "ACTIVE|COMPLETED|ARCHIVED"
        timestamp created_at
        timestamp updated_at
    }
    goal_contributions {
        varchar id PK
        varchar goal_id FK
        varchar user_id FK
        numeric amount "positive"
        date contribution_date
        text note "nullable"
        timestamp created_at
    }
    users {
        varchar id PK
        varchar name
        varchar email UK "case-insensitive index"
        varchar password "BCrypt hash"
        timestamp created_at
    }
    refresh_tokens {
        varchar id PK
        varchar user_id FK
        varchar token_hash UK
        timestamp expires_at
        timestamp created_at
        boolean revoked
        varchar replaced_by_token_hash
    }
    transactions {
        varchar id PK
        varchar user_id FK
        date txn_date
        varchar title
        numeric amount "positive"
        varchar type "INCOME|EXPENSE"
        varchar category "nullable"
        varchar note "nullable"
        varchar source "MANUAL|IMPORT"
        varchar import_job_id FK "nullable"
        varchar fingerprint UK "user-scoped unique"
        varchar category_source "NONE|RULE|MODEL|USER"
        numeric category_confidence "nullable, 0..1"
        varchar category_model_version "nullable"
        boolean category_needs_review
        boolean category_confidence_calibrated
        varchar category_rule "nullable"
        timestamp category_updated_at "nullable"
        timestamp created_at
    }
    investments {
        varchar id PK
        varchar user_id FK
        varchar name
        varchar type
        numeric amount_invested
        numeric current_value "nullable"
        varchar notes
        timestamp created_at
    }
    loans {
        varchar id PK
        varchar user_id FK
        varchar name
        varchar type
        numeric principal
        numeric emi_amount
        numeric interest_rate "numeric(10,4)"
        date start_date
        date end_date
        boolean active
        timestamp created_at
    }
    upload_jobs {
        varchar id PK
        varchar user_id FK
        varchar original_filename
        varchar bank_name
        varchar status
        integer rows_processed
        integer duplicate_rows
        integer rejected_rows
        integer skipped_rows
        integer total_rows
        varchar classification_status "NOT_ATTEMPTED|COMPLETED|PARTIAL|UNAVAILABLE"
        integer classified_rows
        text row_errors_json
        numeric closing_balance "numeric(38,2)"
        date statement_from
        date statement_to
        text error_message
        timestamp created_at
        timestamp completed_at
    }
```

Imported rows reference their originating statement job via `transactions.import_job_id` (foreign key to `upload_jobs.id`), resolving KI-002.

## Tables (migrations `V1` – `V7`)

All ids are application-generated UUID strings (`varchar(255)`). Column names are snake_case (Spring's default
physical naming). Timestamps are `timestamp(6)` and are read and written in UTC (`hibernate.jdbc.time_zone=UTC`).

| Table | Purpose | Constraints beyond the primary key |
|---|---|---|
| `users` | Accounts | `email` unique (`uk_users_email`); `uq_users_lower_email` case-insensitive unique index; `name`, `email`, `password` not null |
| `transactions` | Money movements | `user_id` FK → `users`; `txn_date` not null; `type` check in (`INCOME`, `EXPENSE`); `source` check in (`MANUAL`, `IMPORT`); `category` check (`ck_transactions_category`): null or one of the 19 taxonomy ids; `category_source` check in (`NONE`, `RULE`, `MODEL`, `USER`); **`ck_transactions_category_provenance`: a category exists exactly when `category_source <> 'NONE'`**; `ck_transactions_category_confidence`: `category_confidence` null or within 0..1; `import_job_id` FK → `upload_jobs(id)` on delete set null; `uq_transactions_user_fingerprint` unique on `(user_id, fingerprint)` where fingerprint is not null |
| `investments` | Holdings (snapshot) | `user_id` FK → `users`; `type` check in (`STOCKS`, `MUTUAL_FUND`, `FD`, `CRYPTO`, `GOLD`, `OTHER`); `name`, `amount_invested` not null |
| `loans` | Loans (snapshot) | `user_id` FK → `users`; `type` check in (`HOME`, `CAR`, `PERSONAL`, `EDUCATION`, `OTHER`); `name`, `principal`, `emi_amount`, `interest_rate` not null; `interest_rate` is `numeric(10,4)` |
| `upload_jobs` | State of a statement import | `user_id` FK → `users`; `status` check in (`PENDING`, `PROCESSING`, `COMPLETED`, `FAILED`); `duplicate_rows`, `rejected_rows`, `skipped_rows` not null default 0; `classification_status` check in (`NOT_ATTEMPTED`, `COMPLETED`, `PARTIAL`, `UNAVAILABLE`), default `NOT_ATTEMPTED`; `classified_rows` not null default 0 |
| `refresh_tokens` | Server-side refresh token rotation | `user_id` FK → `users`; `token_hash` unique; `expires_at`, `revoked` not null |
| `budgets` | Monthly overall and category spending limits | `user_id` FK → `users`; `year_month` check format `YYYY-MM`; `amount` check `> 0`; `category` check null or allowed expense category; unique indexes `uq_budgets_user_month_category` and `uq_budgets_user_month_overall` |
| `financial_goals` | Savings goals tracking | `user_id` FK → `users`; `name` not blank; `target_amount` check `> 0`; `current_amount` check `≥ 0`; `status` check in (`ACTIVE`, `COMPLETED`, `ARCHIVED`) |
| `goal_contributions` | Self-tracked goal allocations | `goal_id` FK → `financial_goals` ON DELETE CASCADE; `user_id` FK → `users`; `amount` check `> 0`; `contribution_date` not null |

Money amounts are `numeric(38,2)` (`transactions.amount`, `investments.*`, `loans.principal`, `loans.emi_amount`, `upload_jobs.closing_balance`, `budgets.amount`, `financial_goals.target_amount`, `financial_goals.current_amount`, `goal_contributions.amount`).
Loan interest rate is `numeric(10,4)` allowing up to 4 decimal places (e.g. 8.7550%, resolving KI-026).

**Indexes:**
- Primary keys on all tables.
- `users`: `uk_users_email` (case-preserving), `uq_users_lower_email ON users (lower(email))`.
- `refresh_tokens`: `uq_refresh_tokens_hash ON refresh_tokens (token_hash)`, `idx_refresh_tokens_user_id ON refresh_tokens (user_id)`.
- `transactions`: `idx_transactions_user_date ON transactions (user_id, txn_date DESC, created_at DESC)`, `uq_transactions_user_fingerprint ON transactions (user_id, fingerprint) WHERE fingerprint IS NOT NULL`, `idx_transactions_user_category ON transactions (user_id, category)`, `idx_transactions_import_job_id ON transactions (import_job_id)`.
- `idx_transactions_user_category_source ON transactions (user_id, category_source)` (V5): the uncategorised listing and re-classification.
- `budgets`: `uq_budgets_user_month_category ON budgets (user_id, year_month, category) WHERE category IS NOT NULL`, `uq_budgets_user_month_overall ON budgets (user_id, year_month) WHERE category IS NULL`, `idx_budgets_user_month ON budgets (user_id, year_month)`.
- `financial_goals`: `idx_goals_user_id ON financial_goals (user_id)`.
- `goal_contributions`: `idx_goal_contributions_goal ON goal_contributions (goal_id, contribution_date DESC)`, `idx_goal_contributions_user ON goal_contributions (user_id)`.
- `saved_scenarios`: `idx_saved_scenarios_user_created ON saved_scenarios (user_id, created_at DESC)` (V7).
- Foreign keys: `idx_upload_jobs_user_id ON upload_jobs (user_id)`, `idx_investments_user_id ON investments (user_id)`, `idx_loans_user_id ON loans (user_id)`.

## Flyway rules

| Rule | Detail |
|---|---|
| Location | `backend/src/main/resources/db/migration`; file names `V<number>__<description>.sql` |
| Immutability | **Never edit a migration that has been merged.** Fix forward with a new version. |
| Ordering | Version numbers are assigned in merge order. |
| Validation | `ddl-auto=validate`: Hibernate checks tables and columns exist with compatible types. It does **not** check constraints or indexes — those are guarded by tests. |
| Existing databases | `spring.flyway.baseline-on-migrate=true` with `baseline-version=1`. A non-empty database without Flyway history is recorded as already at version 1 and V1 is **skipped**. Verified with data by `LegacyDatabaseAdoptionTest`. |
| Empty databases | V1 through V5 run and create the schema (`LegacyDatabaseAdoptionTest`, `BackendApplicationTests`). |
| Check constraints | Enum columns have check constraints. Adding an enum value therefore needs a migration that updates the constraint. |

### Writing a new migration (procedure)

1. Add `V<next>__short_description.sql`. Prefer additive changes: new nullable column → back-fill → add `NOT NULL`
   in a later step if needed.
2. Back-fills must be idempotent and deterministic.
3. Extend `LegacyDatabaseAdoptionTest` (or add a sibling) so a database that already holds rows is migrated and the
   rows are asserted afterwards.
4. Update the entity, run `mvnw test` (Hibernate validation will fail if they disagree), then update this document.
5. Before applying to any database that holds real data: take a `pg_dump` first. Migrations are forward-only; there
   are no down-scripts.

## Integrity rules

1. Every user-owned table has `user_id NOT NULL` with a foreign key to `users`.
2. Application code never loads or changes a user-owned row by id alone; it uses `findByIdAndUserId`
   (`OwnershipApiTest`).
3. There are no `ON DELETE CASCADE` rules on primary domain entities and no user-deletion feature.
4. Deleting a transaction, investment or loan removes only that row.
5. A transaction's `amount` is positive in the application.

## Schema migrations history

| Version | Description |
|---|---|
| `V1__baseline.sql` | Baseline tables: `users`, `transactions`, `investments`, `loans`, `upload_jobs`. |
| `V2__auth_refresh_tokens_and_email_index.sql` | `refresh_tokens` table; lowercase email normalization; pre-migration case-variant check; case-insensitive unique index `uq_users_lower_email`. |
| `V3__dated_idempotent_ledger.sql` | `transactions`: `txn_date` (backfilled from note or `created_at::date`), `source`, `import_job_id` FK, user-scoped unique `fingerprint`, category provenance (`category_source`, `category_confidence`, `category_model_version`); `upload_jobs.duplicate_rows`; widens `loans.interest_rate` to `numeric(10,4)`; adds foreign key and ledger query composite indexes. |
| `V4__resilient_ingestion_reports.sql` | `upload_jobs`: adds `rejected_rows`, `skipped_rows`, `row_errors_json`, `closing_balance`, `statement_from`, and `statement_to` for transparent row-level import reporting. |
| `V5__transaction_categorisation.sql` | Categorisation (v0.5.0). `transactions`: adds `category_needs_review`, `category_confidence_calibrated`, `category_rule`, `category_updated_at`; **normalises existing free-text categories** to the canonical taxonomy (known labels mapped — `Food`→`DINING`, `Rent`→`HOUSING`, `EMI`→`LOAN_PAYMENTS`, `Salary`/`Freelance`/`Business`/`Investment Returns`→`INCOME`, `Other`→`UNCATEGORIZED`, …; blank → null; anything else → `UNCATEGORIZED` with the original text appended to `note` as `Previous category: …`, so nothing is lost); marks every pre-existing categorised row `category_source = 'USER'` (only people could set categories before, and automation must never overwrite them); repairs rows that kept a source after their category was cleared; adds the three `CHECK` constraints above and `idx_transactions_user_category_source`. `upload_jobs`: adds `classification_status` and `classified_rows`. Verified with data by `LegacyDatabaseAdoptionTest` and the taxonomy list by `TaxonomyContractTest`. |
| `V6__budgeting_and_financial_goals.sql` | Budgeting & Goals (v0.7.0). Adds `budgets` table with month/amount/category check constraints and partial unique indexes (`uq_budgets_user_month_category`, `uq_budgets_user_month_overall`); adds `financial_goals` table with status constraints (`ACTIVE`, `COMPLETED`, `ARCHIVED`) and positive target amount checks; adds `goal_contributions` table with positive amount check and cascading foreign key to `financial_goals`. Verified by `LegacyDatabaseAdoptionTest` and `BackendApplicationTests`. |
| `V7__saved_scenarios.sql` | Saved scenarios (v0.9.0). Adds `saved_scenarios` (`id`, `user_id` -> `users` ON DELETE CASCADE, `name` <= 80 and not blank, `horizon_months` 1..12, `request_json` and `result_json` as text, `method_version`, `created_at`) with an index on `(user_id, created_at DESC)`. Stores the user-chosen adjustments and the result snapshot only; no ledger data is copied. Verified by `LegacyDatabaseAdoptionTest` (seven history rows) and `SavedScenarioApiTest`. |
| `V8__event_outbox_inbox_and_audit_log.sql` | Transactional outbox, consumer inbox, audit log, and event publication registry (S1-02). |
| `V9__privacy_lifecycle_and_retention.sql` | Privacy lifecycle, deletion grace periods, and retention timestamps (S1-05). |
| `V10__row_level_security_pilot.sql` | Tenant isolation hardening via PostgreSQL Row-Level Security (RLS) pilot across domain tables (S1-06). |
| `V11__idempotency_keys.sql` | RFC/Stripe-style `idempotency_keys` table with unique user-key constraint and RLS pilot integration (S1-04). |
| `V12__transactions_amount_check.sql` | Schema hardening: enforces `CHECK (amount > 0)` on `transactions` using zero-downtime two-phase `NOT VALID` + `VALIDATE` (S1-07). |

`V13__analytics_monthly_summary.sql` (S2-05): schema `analytics`, table `monthly_summary` (primary key `user_id`,
`month`; `user_id` references `users` with `ON DELETE CASCADE`; money `numeric(38,2)`; row-level security as in V10). Derived and rebuildable: never a source of truth.

`V14__reconciler_read_only_role.sql` (S2-02): role `finguard_reconciler` (created without login), `SELECT` on
`transactions`, `upload_jobs`, `event_outbox` and `analytics.monthly_summary`, and `reconciler_read` row-level security
policies on the three of those tables that have row-level security. No write privilege.

## Expand/Contract and Zero-Downtime Migration Policy (S1-07, 09 §6)

Every schema migration must adhere to the rolling-deployment-safe checklist:
1. **Expand-First**: Add new columns as nullable, or with a default value. Never drop or rename a column in the same release as its consumers.
2. **Two-Phase Constraints**: New `CHECK` constraints on high-volume tables (e.g., `transactions`) MUST be added with `NOT VALID` (taking only a millisecond catalog lock) and then validated with `VALIDATE CONSTRAINT` without taking an exclusive table lock.
3. **Concurrent Indexes**: Production indexes must be created with `CREATE INDEX CONCURRENTLY` where supported.
4. **No Destructive Operations**: `DROP COLUMN`, `ALTER ... NOT NULL` without a default, or table rewrites are prohibited in a single step.
5. **Rollback Recovery Statement**: Every migration file must include a header documenting the reverse/recovery SQL statement.

## Planned schema changes (not implemented)

Outline only; exact columns are fixed in the version that implements them. See [RELEASE_PLAN.md](RELEASE_PLAN.md).

| Version | Change |
|---|---|
| v0.8.0 | *(none: forecasts are calculated on demand and not persisted; no migration)* |
| v0.9.0 | *(delivered: `saved_scenarios`, migration V7)* |
| v0.10.0 | Optional recommendation dismissals |

