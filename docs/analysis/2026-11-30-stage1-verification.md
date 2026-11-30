# Stage 1 completion and S2-01 — verification (2026-11-30)

Scope: the work that existed only locally (commit `8d66bf4`: S1-04 idempotency keys, S1-07 schema hardening, S1-08 frontend
code splitting; plus uncommitted S2-01 benchmark files), merged with `main` at `c6d013e` on branch `verify/stage1-complete`.
The merge had no conflicts.

## Results

| Check | Result |
|---|---|
| Backend `mvnw -B test` | First run on the merged tree: 447 tests, **1 failure** (API contract snapshot). After fixes: **454 tests, 0 failures, 0 skipped** |
| Frontend typecheck, lint, tests, build | clean; **158 tests** (156 before the new boundary tests) |
| `npm audit --audit-level=high` | passes (7 moderate remain) |
| gitleaks (history), OSV-Scanner | no findings (one dated exception in `osv-scanner.toml`) |
| Docs check | passes |
| Local staging stack (PostgreSQL 18, containers) | healthy; smoke test 6/6; restore drill passed; Flyway V10-V12 applied; `ck_transactions_positive_amount` validated |
| Browser, staging | register, dashboard, transactions and forecast pages load; no console errors |
| AI service | not re-run here: identical to `main`, whose CI is green |

## Found and fixed

Each idempotency defect was reproduced by a failing test in `IdempotencyHardeningTest` (6 of 7 failed before the fix).

| # | Severity | Finding | Fix |
|---|---|---|---|
| 1 | High | The filter applied to every authenticated request with the header: a keyed account export was stored in full, with a SHA-256 of the password-bearing request body (far cheaper to guess than the BCrypt hash) | explicit list of `POST` creation endpoints (ADR-018) |
| 2 | High | Account deletion left replay bodies (financial data) behind | deleted in the ordered hard delete |
| 3 | Medium | 4xx responses were cached and replayed for 24 hours (a 409 stayed a 409 after the conflict was gone) | only `2xx` is stored |
| 4 | Medium | A claim left `PROCESSING` by a crash blocked the key for 24 hours | conditional takeover after 5 minutes |
| 5 | Medium | Keyed JSON bodies were buffered without limit | 1 MB cap, `413` |
| 6 | Low | `GET` and other methods wrote cache rows | `POST` only |
| 7 | Medium | `V12` claimed non-blocking two-phase validation but ran in one transaction, holding the exclusive lock during the scan | `executeInTransaction=false` script config (checksum unchanged) |
| 8 | Low | Contract snapshot not updated for the new exposed header `Idempotent-Replayed` | golden file updated (2 lines, intended change) |
| 9 | Low | A page chunk that fails to download left a blank screen (new with lazy routes) | `LoadErrorBoundary` with a reload button |

## Claims that do not hold (left open)

* Per-request server timeout: not implemented (KI-065).
* S1-08: no Playwright suite, axe checks or TypeScript 7 pilot (KI-066). The bundle claim holds: initial script 235.9 kB.
* Idempotency limits: unused by the web app; result not atomic with the business write (KI-067).
* S2-01 benchmark figures (p95 1.68 s) were **not** independently reviewed: the benchmark test passes as part of the suite,
  but it measures the parser, not the whole import path, so ADR-005's end-to-end threshold is argued from parser numbers.

## Architecture analysis (Archify code analysis)

Raw output is generated into `docs/code-analysis/` (git-ignored, about 16 MB). Static signals only; none is proof of a defect.

| Language | Findings (warnings) | Main signals |
|---|---|---|
| Java | 24 (10) | high complexity: `HeaderDrivenStatementParser` (55), `BudgetService.getMonthlyOverview` (37); one import cycle `Transaction` / `TransactionCategory`; `common`, `identity`, `ledger` are the concentration points |
| TypeScript | 32 (12) | `ScenarioSimulatorCard` (complexity 86, 405 lines) is the clearest refactoring target; `features` and `shared` have no entry files; two findings come from a generated JaCoCo script under `backend/target` and can be ignored |
| Python | 5 (3) | `evaluate.compute_metrics` (37) |

The only finding in the new idempotency code is `doFilterInternal` complexity 17 (information level).

## Not done

No load test, no multi-instance test, no screen-reader pass, no independent human review.
