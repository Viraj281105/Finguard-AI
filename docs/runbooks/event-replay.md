# Event Outbox, Consumer Inbox & Dead-Letter Replay Runbook (S1-02)

## 1. Overview

FinGuard-AI uses a **PostgreSQL Transactional Outbox + Consumer Inbox** pattern (`event_outbox`, `processed_event`, `event_dead_letter`) to decouple derived projections and audit records (`audit_log`) from authoritative ledger transactions without introducing an external message broker (ADR-004).

- **Producer Atomicity:** Domain events (`com.finguard.import.completed`, `com.finguard.ledger.period_changed`, `com.finguard.transaction.category_reviewed`, `com.finguard.account.deletion_requested`) are inserted into `event_outbox` inside the same database transaction as the ledger write.
- **At-Least-Once Delivery / Effectively-Once Effect:** Each `DomainEventConsumer` executes inside a transaction guarded by `INSERT INTO processed_event (consumer, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING`.
- **Delivery:** after commit on a two-thread executor (`events-*`), with the scheduled relay (every 5 s) as the retry and crash-recovery path. A failing consumer is retried up to 3 times, then dead-lettered.
- **SLO-5 Lag Monitoring:** `finguard_outbox_oldest_pending_seconds` measures the age of the oldest unpublished row in `event_outbox` (`WHERE published_at IS NULL`). Alert `FinGuardOutboxProjectionLagBreach` fires if lag exceeds `60s` for `2m`.

---

## 2. Inspecting Pending & Dead-Lettered Events

### Check Unpublished Outbox Queue
```sql
SELECT id, event_type, tenant, occurred_at, attempts, last_error
FROM event_outbox
WHERE published_at IS NULL
ORDER BY occurred_at ASC;
```

### Check Dead-Letter Queue (`event_dead_letter`)
```sql
SELECT id, event_id, consumer, event_type, error, attempts, failed_at
FROM event_dead_letter
ORDER BY failed_at DESC
LIMIT 50;
```

---

## 3. Replaying Failed or Historical Events

Because every consumer is idempotent and recomputes state rather than applying blind deltas, events can be safely replayed by clearing the `processed_event` receipt for the target consumer and resetting `published_at` on `event_outbox`:

```sql
BEGIN;

-- 1. Remove the inbox deduplication receipt for the specific consumer and event(s)
DELETE FROM processed_event
WHERE consumer = 'audit-writer'
  AND event_id = '<event-uuid>';

-- 2. Re-open the outbox row so the scheduled relay (every 5s) re-delivers it
UPDATE event_outbox
SET published_at = NULL,
    attempts = 0,
    last_error = NULL
WHERE id = '<event-uuid>';

-- 3. Optional: clean up resolved dead-letter entry
DELETE FROM event_dead_letter
WHERE event_id = '<event-uuid>'
  AND consumer = 'audit-writer';

COMMIT;
```

---

## 4. Derived analytics (`analytics-refresh`, S2-05)

`analytics.monthly_summary` holds per-user monthly figures. It is a cache of the ledger: the analytics API still reads
the ledger itself, and the table can be dropped and rebuilt at any time (ADR-020).

**Replay a user's events** (events still inside their retention period):

```sql
BEGIN;
DELETE FROM analytics.monthly_summary WHERE user_id = '<user-id>';
DELETE FROM processed_event
 WHERE consumer = 'analytics-refresh'
   AND event_id IN (SELECT id FROM event_outbox WHERE tenant = 'user:<user-id>');
UPDATE event_outbox SET published_at = NULL, attempts = 0, last_error = NULL WHERE tenant = 'user:<user-id>';
COMMIT;
```
Every consumer sees the reopened events again; those that already handled them skip them through the inbox.

**Rebuild everything from the ledger** (events purged, table dropped, or figures distrusted): start one backend instance
with `ANALYTICS_REFRESH_REBUILD_ON_START=true`, wait for `Rebuilt analytics.monthly_summary: N user-months recomputed`
in the log, then remove the setting. The same procedure backfills data that existed before migration V13.

**Check it:** the query below lists user-months present in the ledger but missing from the summary (expect none).

```sql
SELECT user_id, to_char(txn_date, 'YYYY-MM') AS month FROM transactions
EXCEPT SELECT user_id, month FROM analytics.monthly_summary;
```

**Switch off:** `ANALYTICS_REFRESH_ENABLED=false`. Events are then marked delivered without effect, so rebuild after
switching it on again.

### Failure-mode drills

| Drill | Covered by | Expected |
|---|---|---|
| Same event delivered repeatedly | `AnalyticsRefreshConsumerTest.deliveringTheSameEventsAgainChangesNothing` | rows and inbox unchanged |
| Replay after deleting rows and receipts | `...replayingTheEventsProducesIdenticalFigures` | identical figures |
| Events gone, rebuild from ledger | `...theSummaryCanBeRebuiltFromTheLedgerAlone` | identical figures, stale months removed |
| Two refreshes of one month overlap | `...aSlowRefreshCannotOverwriteALaterOneWithStaleFigures` | later ledger state wins |
| Restricted database role on the relay thread | `...aRestrictedDatabaseRoleWithoutASignedInUserStillSeesTheLedger` | figures refreshed |
| Account deleted with events pending | `...deletingTheAccountRemovesItsSummaries` | no rows return |
| Account deleted while a refresh is in flight | `...aRefreshThatOverlapsAccountDeletionLeavesNoSummaryBehind` | the late write is refused |
| 50 batches saved at once | `AnalyticsRefreshLoadTest` | p99 lag under 60 s, no dead letters |

---

## 5. Emergency Kill-Switch (`events.enabled=false`)

If a consumer defect causes unexpected load, set `EVENTS_ENABLED=false` (or `events.enabled=false`) to make `OutboxEventService` a no-op without rolling back the V8 schema migration.
