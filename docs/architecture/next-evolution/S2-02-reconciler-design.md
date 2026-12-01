# S2-02 — Ledger reconciler: design and plan

**Status:** approved 2026-11-30, implemented 2026-12-01. **Decision record:** [ADR-021](11-architecture-decision-records.md).
**Source:** [04 §6](04-service-boundaries-and-contracts.md#6-go-reconciler-contract-i-4), [07 Project G](07-project-catalog.md),
[08 S2-02](08-implementation-roadmap.md).

## 1. Intent
A program that shares no code with the backend recomputes the monthly figures from `transactions`, compares them with
`analytics.monthly_summary`, checks the other ledger invariants, and fails on any difference.

## 2. Design

| Subject | Decision |
|---|---|
| Language, place | Go module in `reconciler/`, one binary, no backend code imported. |
| Database role | `finguard_reconciler`: `SELECT` on `transactions`, `upload_jobs`, `event_outbox`, `analytics.monthly_summary`. Created `NOLOGIN` by migration `V14`; a deployment adds `LOGIN` and a password. |
| Row-level security | An added `SELECT` policy `USING (current_user = 'finguard_reconciler')`. No `BYPASSRLS`, no bypass setting. Written against `current_user` so that restoring a dump does not need the role to exist. |
| Snapshot | All reads in one `REPEATABLE READ`, read-only transaction. |
| Months still in flight | A user-month named by an unpublished `ledger.period_changed` event is **deferred**, not compared, and counted in the report. An event older than the threshold fails the outbox check instead of hiding the month for ever. |
| Money | Integer paise in `math/big`; no floating point. Savings rate: half-up (away from zero) to two decimals. |
| Checks | `monthly_summary`, `import_row_counts` (completed jobs), `category_direction`, `fingerprint_uniqueness`, `outbox_lag`, `amount_scale`. |
| Output | `report.json` (schema in `contracts/reconciliation/`), Prometheus textfile metrics, exit `0` all pass, `1` differences, `2` could not run. |
| Configuration | Connection string from `FINGUARD_RECONCILER_DSN` (never a flag); flags `--user`, `--month`, `--outbox-max-age`, `--report`, `--metrics`. |
| Golden dataset | `contracts/golden/ledger-golden.json`: hand-computed figures, checked by the Java definition and the Go one. |
| Scale and fault injection | Seed 1,000 users × 24 months into staging, let the **backend** build the summary, run the reconciler, alter one row by 0.01, expect exit `1` naming it, rebuild, expect exit `0`. |
| Nightly and alert | A scheduled GitHub Actions workflow runs that drill; a failed run notifies. Prometheus rules cover failed and stale runs. |

**Left out, on purpose.** The comparison "on a sample, the live API" would need users' credentials; the Java golden test
covers the definition the API uses instead. There is no always-on staging environment and no textfile collector in the
local observability stack, so the alert rules are validated but cannot fire there.

**Alternatives.** SQL checks only (same language and habits as the code under test, and the roadmap asks for an
independent implementation); a Java batch job (shares the definitions it should be testing).

**Dependencies.** Go modules `pgx`, `testcontainers-go`, `rapid`; image `gcr.io/distroless/static`. Java property tests use
plain JUnit with a fixed random seed: no new library.

## 3. Plan

Global constraints: Go 1.27; PostgreSQL 18; synthetic data only; no secrets in logs, reports or arguments; every
behaviour gets a failing test first.

| # | Task | Files | Proven by |
|---|---|---|---|
| 1 | Golden dataset and both definitions | `contracts/golden/`, `reconciler/internal/ledger/`, `backend/.../golden/` | Go and Java golden tests; property tests, 10,000 cases |
| 2 | Role, policies, grants | `V14__reconciler_role.sql` | Go integration test: reads all tenants; `INSERT`, `UPDATE`, `DELETE` refused |
| 3 | Checks over a snapshot | `reconciler/internal/checks/` | testcontainers: clean data passes; one injected fault per check is reported |
| 4 | Report, metrics, command, fuzz | `reconciler/internal/report/`, `reconciler/cmd/reconciler/`, `contracts/reconciliation/` | schema and exit-code tests; `go test -fuzz` |
| 5 | Scale and fault drill | `scripts/reconcile-drill.mjs` | run on local staging |
| 6 | Container, CI, nightly, alerts | `reconciler/Dockerfile`, `.github/workflows/`, `ops/observability/alerts.yml` | image runs as non-root; `promtool`; `actionlint` in CI |
| 7 | Docs | runbook, ADR-021, `KNOWN_ISSUES.md`, `PROGRESS.md` | `scripts/check-docs.py` |

**Review focus** (inputs most likely to bite): a month holding only transfers (a row with zeros, not no row); a refund
larger than the month's spending; income of zero (savings rate absent, not zero); a savings rate exactly on a half at both
signs; an event still being processed while the reconciler runs.

## 4. As built (2026-12-01)

All seven tasks are implemented. Differences from the plan above:

- No `jqwik`: its user guide states it is not meant for AI coding agents. The Java property test uses plain JUnit with a
  fixed seed (10,000 cases).
- A selector that matches no user-month and finds nothing exits `2`, so a typing mistake cannot read as clean.
- The visibility guard covers every table read, so row-level security added to one of them later stops the run.
- Incompatible category rows live in a separate golden user: both definitions count them, the clean-ledger tests skip them.
- The multi-stage `Dockerfile` builder is built by CI; locally only the runtime stage was verified, with a binary
  compiled on the host.

Operation: [reconciliation runbook](../../runbooks/reconciliation.md).
