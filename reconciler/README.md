# Ledger reconciler

Independent, read-only check of the ledger and its derived figures (roadmap S2-02). Operation:
[reconciliation runbook](../docs/runbooks/reconciliation.md).

| Path | Holds |
|---|---|
| `cmd/reconciler/` | command line, exit status |
| `internal/ledger/` | the figure definitions, written independently of the backend |
| `internal/checks/` | the six checks over one database snapshot |
| `internal/report/` | `report.json` and metrics |
| `internal/testdb/` | PostgreSQL 18 test harness (applies the backend's migrations) |

Tests need Docker, apart from `internal/ledger` and `internal/report`:

```powershell
go test ./...
```

```powershell
go test ./internal/ledger '-rapid.checks=10000'
```

A change to how the backend counts money must change `contracts/golden/ledger-golden.json` by hand, then both
implementations.
