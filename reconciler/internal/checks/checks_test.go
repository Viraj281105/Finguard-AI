package checks_test

import (
	"context"
	"errors"
	"os"
	"slices"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgconn"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/checks"
	"github.com/Viraj281105/Finguard-AI/reconciler/internal/testdb"
)

func TestMain(m *testing.M) { os.Exit(testdb.Main(m)) }

func run(t *testing.T, db *testdb.Ledger, options checks.Options) checks.Outcome {
	t.Helper()
	if options.OutboxMaxAge == 0 {
		options.OutboxMaxAge = 15 * time.Minute
	}
	outcome, err := checks.Run(context.Background(), db.Reconciler, options)
	if err != nil {
		t.Fatal(err)
	}
	return outcome
}

func failing(o checks.Outcome) []string {
	names := []string{}
	for _, r := range o.Checks {
		if r.Violations > 0 {
			names = append(names, r.Name)
		}
	}
	slices.Sort(names)
	return names
}

func result(t *testing.T, o checks.Outcome, name string) checks.Result {
	t.Helper()
	for _, r := range o.Checks {
		if r.Name == name {
			return r
		}
	}
	t.Fatalf("no check %s in %+v", name, o)
	return checks.Result{}
}

func expectFailing(t *testing.T, o checks.Outcome, want ...string) {
	t.Helper()
	if got := failing(o); !slices.Equal(got, want) && !(len(got) == 0 && len(want) == 0) {
		t.Fatalf("failing checks %v, want %v\n%+v", got, want, o.Checks)
	}
}

func TestTheGoldenLedgerPassesEveryCheck(t *testing.T) {
	o := run(t, testdb.New(t), checks.Options{})
	expectFailing(t, o)
	if len(o.Checks) != 6 || o.MonthsCompared != 11 || o.MonthsDeferred != 0 {
		t.Fatalf("checks %d, compared %d, deferred %d", len(o.Checks), o.MonthsCompared, o.MonthsDeferred)
	}
}

func TestTheRoleCanOnlyRead(t *testing.T) {
	db := testdb.New(t)
	ctx := context.Background()
	// Neither setting may help: permission, not a session flag, is what stops writes.
	for _, sql := range []string{"SET default_transaction_read_only = off", "SET app.bypass_rls = 'on'"} {
		if _, err := db.Reconciler.Exec(ctx, sql); err != nil {
			t.Fatal(err)
		}
	}
	for _, sql := range []string{
		"INSERT INTO transactions (id) VALUES ('x')", "UPDATE transactions SET amount = 1", "DELETE FROM transactions",
		"INSERT INTO analytics.monthly_summary (user_id) VALUES ('x')", "UPDATE analytics.monthly_summary SET income = 0",
		"DELETE FROM analytics.monthly_summary", "UPDATE upload_jobs SET total_rows = 0", "DELETE FROM event_outbox",
		"SELECT * FROM users", "SELECT * FROM loans", "TRUNCATE transactions",
	} {
		_, err := db.Reconciler.Exec(ctx, sql)
		var refused *pgconn.PgError
		if !errors.As(err, &refused) || refused.Code != "42501" {
			t.Errorf("%s: want permission denied, got %v", sql, err)
		}
	}
}

func TestARoleThatWouldSeeNothingIsAnErrorNotAPass(t *testing.T) {
	db := testdb.New(t)
	db.Exec("DROP ROLE IF EXISTS blind_observer")
	db.Exec("CREATE ROLE blind_observer LOGIN PASSWORD '" + testdb.Password + "'")
	db.Exec("GRANT SELECT ON transactions, upload_jobs, event_outbox TO blind_observer")
	db.Exec("GRANT USAGE ON SCHEMA analytics TO blind_observer")
	db.Exec("GRANT SELECT ON analytics.monthly_summary TO blind_observer")
	t.Cleanup(func() {
		db.Exec("DROP OWNED BY blind_observer")
		db.Exec("DROP ROLE blind_observer")
	})
	blind := testdb.Connect(t, db.URL("blind_observer"))
	if o, err := checks.Run(context.Background(), blind, checks.Options{OutboxMaxAge: time.Minute}); err == nil {
		t.Fatalf("row-level security hides every row from this role, yet the run reported %+v", o)
	}
}

func TestAMissingReadPolicyIsAnErrorNotAPass(t *testing.T) {
	db := testdb.New(t)
	db.Exec("DROP POLICY reconciler_read ON analytics.monthly_summary")
	db.Exec("DROP POLICY reconciler_read ON transactions")
	if o, err := checks.Run(context.Background(), db.Reconciler, checks.Options{OutboxMaxAge: time.Minute}); err == nil {
		t.Fatalf("without the policy nothing is visible, yet the run reported %+v", o)
	}
}

func TestOnePaisaIsReportedWithUserMonthAndDelta(t *testing.T) {
	db := testdb.New(t)
	db.Exec("UPDATE analytics.monthly_summary SET income = income + 0.01 WHERE user_id = 'golden-a' AND month = '2026-02'")

	o := run(t, db, checks.Options{})

	expectFailing(t, o, checks.MonthlySummary)
	r := result(t, o, checks.MonthlySummary)
	want := checks.Sample{User: "golden-a", Month: "2026-02", Field: "income", Expected: "40000.00", Actual: "40000.01", Delta: "0.01"}
	if r.Violations != 1 || r.Delta.String() != "1" || len(r.Samples) != 1 || r.Samples[0] != want {
		t.Fatalf("%+v", r)
	}
}

func TestEverySummaryFieldIsCompared(t *testing.T) {
	for column, change := range map[string]string{
		"gross_expenses": "gross_expenses + 1", "refunds": "refunds + 1", "expenses": "expenses + 1",
		"net_cash_flow": "net_cash_flow - 1", "savings_rate": "NULL", "transaction_count": "transaction_count + 1",
	} {
		t.Run(column, func(t *testing.T) {
			db := testdb.New(t)
			db.Exec("UPDATE analytics.monthly_summary SET " + column + " = " + change + " WHERE user_id = 'golden-a' AND month = '2026-03'")
			r := result(t, run(t, db, checks.Options{}), checks.MonthlySummary)
			if r.Violations != 1 || r.Samples[0].Field != column {
				t.Fatalf("%+v", r)
			}
		})
	}
}

func TestMissingAndLeftOverSummaryRowsAreReported(t *testing.T) {
	db := testdb.New(t)
	db.Exec("DELETE FROM analytics.monthly_summary WHERE user_id = 'golden-b' AND month = '2026-01'") // all zeros
	db.Exec(`INSERT INTO analytics.monthly_summary (user_id, month, income, gross_expenses, refunds, expenses,
		net_cash_flow, transaction_count) VALUES ('golden-b', '2019-01', 1, 0, 0, 0, 1, 1)`)

	r := result(t, run(t, db, checks.Options{}), checks.MonthlySummary)

	if r.Violations != 2 || r.Delta.String() != "200" {
		t.Fatalf("%+v", r)
	}
	got := []string{}
	for _, s := range r.Samples {
		got = append(got, s.Month+" "+s.Expected+"/"+s.Actual)
	}
	slices.Sort(got)
	if !slices.Equal(got, []string{"2019-01 no row/row", "2026-01 row/no row"}) {
		t.Fatal(got)
	}
}

func TestAMonthStillBeingProcessedIsDeferredNotFailed(t *testing.T) {
	db := testdb.New(t)
	db.Exec("UPDATE analytics.monthly_summary SET income = 0 WHERE user_id = 'golden-a' AND month = '2026-01'")
	db.PendingEvent("golden-a", "2026-01", time.Second)

	o := run(t, db, checks.Options{})

	expectFailing(t, o)
	if o.MonthsDeferred != 1 || o.MonthsCompared != 10 {
		t.Fatalf("deferred %d, compared %d", o.MonthsDeferred, o.MonthsCompared)
	}
}

func TestAnEventPendingTooLongNoLongerHidesItsMonth(t *testing.T) {
	db := testdb.New(t)
	db.Exec("UPDATE analytics.monthly_summary SET income = 0 WHERE user_id = 'golden-a' AND month = '2026-01'")
	db.PendingEvent("golden-a", "2026-01", 2*time.Hour)

	o := run(t, db, checks.Options{})

	expectFailing(t, o, checks.MonthlySummary, checks.OutboxLag)
}

func TestEachInvariantReportsItsOwnFault(t *testing.T) {
	t.Run("import row counts", func(t *testing.T) {
		db := testdb.New(t)
		insert := `INSERT INTO upload_jobs (id, user_id, bank_name, original_filename, status, total_rows, rows_processed,
			duplicate_rows, rejected_rows, skipped_rows, classification_status, classified_rows, created_at)
			VALUES ($1, 'golden-a', 'HDFC', 'synthetic.csv', $2, $3, 3, 1, 1, 0, 'NOT_ATTEMPTED', 0, now())`
		db.Exec(insert, "adds-up", "COMPLETED", 5)
		db.Exec(insert, "still-running", "PROCESSING", 99)
		expectFailing(t, run(t, db, checks.Options{}))
		db.Exec(insert, "one-short", "COMPLETED", 6)

		o := run(t, db, checks.Options{})

		expectFailing(t, o, checks.ImportRowCounts)
		if s := result(t, o, checks.ImportRowCounts).Samples; len(s) != 1 || s[0].Field != "job one-short" || s[0].Expected != "6" || s[0].Actual != "5" {
			t.Fatalf("%+v", s)
		}
	})
	t.Run("category against direction", func(t *testing.T) {
		db := testdb.New(t)
		// A card payment on money coming in. It counts like the transfer it replaces, so only this check objects.
		db.Exec("UPDATE transactions SET category = 'CARD_PAYMENTS' WHERE id = 'golden-b-01'")

		o := run(t, db, checks.Options{})

		expectFailing(t, o, checks.CategoryDirection)
	})
	t.Run("fingerprints", func(t *testing.T) {
		db := testdb.New(t)
		db.Exec("DROP INDEX uq_transactions_user_fingerprint")
		db.Exec("UPDATE transactions SET fingerprint = 'same' WHERE id IN ('golden-a-00', 'golden-a-01')")
		expectFailing(t, run(t, db, checks.Options{}), checks.FingerprintUniqueness)
	})
	t.Run("amount scale", func(t *testing.T) {
		db := testdb.New(t)
		db.Exec("ALTER TABLE transactions ALTER COLUMN amount TYPE numeric(38,4)")
		db.Exec("UPDATE transactions SET amount = 80.0050 WHERE id = 'golden-b-02'")
		// The month cannot be added up exactly any more, so both checks object.
		expectFailing(t, run(t, db, checks.Options{}), checks.AmountScale, checks.MonthlySummary)
	})
	t.Run("outbox", func(t *testing.T) {
		db := testdb.New(t)
		db.PendingEvent("golden-a", "2020-01", time.Hour)
		expectFailing(t, run(t, db, checks.Options{}), checks.OutboxLag)
	})
}

func TestTheSelectorLimitsWhatIsCompared(t *testing.T) {
	db := testdb.New(t)
	db.Exec("UPDATE analytics.monthly_summary SET income = income + 1 WHERE user_id = 'golden-a' AND month = '2026-02'")

	if o := run(t, db, checks.Options{User: "golden-b"}); len(failing(o)) != 0 || o.MonthsCompared != 6 {
		t.Fatalf("%+v", o)
	}
	if o := run(t, db, checks.Options{Month: "2026-01"}); len(failing(o)) != 0 || o.MonthsCompared != 2 {
		t.Fatalf("%+v", o)
	}
	expectFailing(t, run(t, db, checks.Options{User: "golden-a", Month: "2026-02"}), checks.MonthlySummary)
}

func TestAllReadsSeeOneSnapshotAndWriteNothing(t *testing.T) {
	db := testdb.New(t)
	run(t, db, checks.Options{})
	var isolation, readOnly string
	// The run leaves the connection idle and usable, outside any transaction.
	err := db.Reconciler.QueryRow(context.Background(),
		"SELECT current_setting('transaction_isolation'), current_setting('transaction_read_only')").Scan(&isolation, &readOnly)
	if err != nil || isolation != "read committed" || readOnly != "off" {
		t.Fatal(isolation, readOnly, err)
	}
}

// Whatever table gains row-level security later, the run must refuse rather than quietly see nothing of it.
func TestRowSecurityWithoutAReadPolicyOnAnyReadTableIsAnError(t *testing.T) {
	for _, table := range []string{"transactions", "upload_jobs", "event_outbox", "analytics.monthly_summary"} {
		t.Run(table, func(t *testing.T) {
			db := testdb.New(t)
			db.Exec("ALTER TABLE " + table + " ENABLE ROW LEVEL SECURITY")
			db.Exec("DROP POLICY IF EXISTS reconciler_read ON " + table)
			o, err := checks.Run(context.Background(), db.Reconciler, checks.Options{OutboxMaxAge: time.Minute})
			if err == nil {
				t.Fatalf("rows of %s are hidden from this role, yet the run reported %+v", table, o)
			}
		})
	}
}
