# Reconciliation Runbook (S2-02)

The reconciler (`reconciler/`, Go) recomputes monthly figures from `transactions`, compares them with
`analytics.monthly_summary`, and checks the other ledger rules. It shares no code with the backend and can only read.
Design: [S2-02 design](../architecture/next-evolution/S2-02-reconciler-design.md), ADR-021.

## 1. Enable the database role (once per database)

Migration `V14` creates `finguard_reconciler` without a login. As an administrator, in `psql`:

```text
\password finguard_reconciler
ALTER ROLE finguard_reconciler LOGIN;
```

`\password` prompts for the value and keeps it out of shell and server logs. Store it in the secret store of whatever
runs the job. Never commit it or pass it as a command argument.

**After a restore** made with `--no-privileges` (as `scripts/restore-drill` does) the grants are gone. Re-run the `GRANT`
statements of `V14__reconciler_read_only_role.sql`; the read policies are restored with the tables.

## 2. Run it

```powershell
docker build -t finguard-reconciler reconciler
```

The connection string comes from the environment variable `FINGUARD_RECONCILER_DSN`
(`postgres://finguard_reconciler:<password>@<host>:5432/<database>`; use TLS settings that fit the server).

```powershell
docker run --rm -e FINGUARD_RECONCILER_DSN -v "${PWD}/out:/out" finguard-reconciler -report /out/report.json -metrics /out/reconcile.prom
```

On Linux add `--user "$(id -u):$(id -g)"` so the container can write to the mounted directory.

| Flag | Default | Meaning |
|---|---|---|
| `-user` | all | compare one user id |
| `-month` | all | compare one month, `YYYY-MM` |
| `-outbox-max-age` | `15m` | an older unpublished event is stuck; a younger one defers its month |
| `-report` | `report.json` | report file ([schema](../../contracts/reconciliation/report.v1.json)) |
| `-metrics` | none | Prometheus textfile to write |
| `-timeout` | `10m` | give up after this long |

| Exit | Meaning |
|---|---|
| `0` | every check passed |
| `1` | differences found: read the report |
| `2` | the checks could not run (configuration, connection, permissions, or a selection that matches nothing) |

The report names user ids and amounts. Treat it as personal data: it is written readable by its owner only.

## 3. When a check fails

| Check | Means | First action |
|---|---|---|
| `monthly_summary` | a stored month differs from the ledger | rebuild ([event replay](event-replay.md)), run again. A difference that returns is a defect in one of the two definitions: compare against `contracts/golden/ledger-golden.json` |
| `import_row_counts` | a finished import's counts do not add up to its total | inspect the job named in the sample |
| `category_direction` | a category sits on the wrong direction of money | rows older than the taxonomy rules can do this; correct the category in the app |
| `fingerprint_uniqueness` | a duplicate imported row | check that index `uq_transactions_user_fingerprint` exists |
| `outbox_lag` | events not published for longer than the threshold | [event replay](event-replay.md): inspect the queue and the dead letters |
| `amount_scale` | an amount with more than two decimals | check the column type of `transactions.amount` |

`months deferred` in the report counts user-months with an event still being processed. A few are normal on a busy
system. Before the first run on data that predates `V13`, rebuild the summary.

## 4. Nightly run and alerts

`.github/workflows/reconcile.yml` runs nightly (and on pull requests that touch the reconciler or migrations): staging
stack, synthetic ledger of 1,000 users over 24 months, drill, report artifact. A failed scheduled run is the
notification. Locally, after `scripts/staging-up`:

```powershell
node scripts/reconcile-drill.mjs
```

The drill writes to the ledger and sets the role's password: **staging only**.

`ops/observability/alerts.yml` defines `FinGuardReconciliationFailed` and `FinGuardReconciliationStale`
(`promtool test rules alerts_reconcile_test.yml`). They receive data only where a node_exporter textfile collector reads
the `-metrics` file; the local observability stack has none.
