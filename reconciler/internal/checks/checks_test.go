package checks_test

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/testcontainers/testcontainers-go"
	"github.com/testcontainers/testcontainers-go/wait"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/checks"
	"github.com/Viraj281105/Finguard-AI/reconciler/internal/golden"
)

const (
	repo         = "../../../"
	testPassword = "reconciler-test-only"
)

var (
	address   string // host:port of the test server
	databases atomic.Int64
)

// One PostgreSQL 18 server for the package; the schema comes from the application's own migrations, and every test gets
// a fresh copy of it holding the golden ledger and the hand-computed summary.
func TestMain(m *testing.M) {
	os.Exit(run(m))
}

func run(m *testing.M) int {
	ctx := context.Background()
	server, err := testcontainers.Run(ctx, "postgres:18",
		testcontainers.WithEnv(map[string]string{"POSTGRES_PASSWORD": "postgres"}),
		testcontainers.WithExposedPorts("5432/tcp"),
		testcontainers.WithWaitStrategy(wait.ForLog("database system is ready to accept connections").
			WithOccurrence(2).WithStartupTimeout(90*time.Second)))
	defer func() { _ = testcontainers.TerminateContainer(server) }()
	if err != nil {
		fmt.Println("cannot start PostgreSQL:", err)
		return 1
	}
	if address, err = server.PortEndpoint(ctx, "5432/tcp", ""); err != nil {
		fmt.Println(err)
		return 1
	}
	if err := buildTemplate(ctx); err != nil {
		fmt.Println("cannot build the schema:", err)
		return 1
	}
	return m.Run()
}

func dsn(user, password, database string) string {
	return fmt.Sprintf("postgres://%s:%s@%s/%s?sslmode=disable", user, password, address, database)
}

func buildTemplate(ctx context.Context) error {
	admin, err := pgx.Connect(ctx, dsn("postgres", "postgres", "postgres"))
	if err != nil {
		return err
	}
	defer admin.Close(ctx)
	if _, err := admin.Exec(ctx, "CREATE DATABASE template_ledger"); err != nil {
		return err
	}
	db, err := pgx.Connect(ctx, dsn("postgres", "postgres", "template_ledger"))
	if err != nil {
		return err
	}
	defer db.Close(ctx)
	files, err := filepath.Glob(repo + "backend/src/main/resources/db/migration/V*.sql")
	if err != nil || len(files) < 14 {
		return fmt.Errorf("found %d migrations: %v", len(files), err)
	}
	version := func(path string) int {
		name := filepath.Base(path)
		n, _ := strconv.Atoi(name[1:strings.Index(name, "__")])
		return n
	}
	sort.Slice(files, func(i, j int) bool { return version(files[i]) < version(files[j]) })
	for _, file := range files {
		script, err := os.ReadFile(file)
		if err != nil {
			return err
		}
		if _, err := db.PgConn().Exec(ctx, string(script)).ReadAll(); err != nil {
			return fmt.Errorf("%s: %w", filepath.Base(file), err)
		}
	}
	_, err = db.Exec(ctx, "ALTER ROLE finguard_reconciler LOGIN PASSWORD '"+testPassword+"'")
	return err
}

// ledgerDB is a fresh database: admin writes to it, reconciler is the connection under test.
type ledgerDB struct {
	t          *testing.T
	name       string
	admin      *pgx.Conn
	reconciler *pgx.Conn
}

func newLedger(t *testing.T) *ledgerDB {
	t.Helper()
	ctx := context.Background()
	name := fmt.Sprintf("ledger_%d", databases.Add(1))
	server := connect(t, dsn("postgres", "postgres", "postgres"))
	if _, err := server.Exec(ctx, "CREATE DATABASE "+name+" TEMPLATE template_ledger"); err != nil {
		t.Fatal(err)
	}
	db := &ledgerDB{t: t, name: name, admin: connect(t, dsn("postgres", "postgres", name))}
	db.reconciler = connect(t, dsn("finguard_reconciler", testPassword, name))
	db.seedGolden()
	return db
}

func connect(t *testing.T, url string) *pgx.Conn {
	t.Helper()
	conn, err := pgx.Connect(context.Background(), url)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close(context.Background()) })
	return conn
}

func (db *ledgerDB) exec(sql string, args ...any) {
	db.t.Helper()
	if _, err := db.admin.Exec(context.Background(), sql, args...); err != nil {
		db.t.Fatalf("%s: %v", sql, err)
	}
}

func (db *ledgerDB) seedGolden() {
	db.t.Helper()
	data, err := golden.Load(repo + "contracts/golden/ledger-golden.json")
	if err != nil {
		db.t.Fatal(err)
	}
	for _, user := range data.Users {
		if user.Invalid {
			continue
		}
		db.exec("INSERT INTO users (id, name, email, password, created_at) VALUES ($1::text, 'Synthetic', $1::text || '@example.com', 'x', now())", user.ID)
		for i, x := range user.Transactions {
			source := "USER"
			if x.Category == nil {
				source = "NONE"
			}
			db.exec(`INSERT INTO transactions (id, user_id, title, amount, type, source, txn_date, category, category_source,
				category_needs_review, fingerprint, created_at)
				VALUES ($1, $2, 'synthetic', $3::text::numeric, $4, 'MANUAL', $5::text::date, $6, $7, $8, $1, now())`,
				fmt.Sprintf("%s-%02d", user.ID, i), user.ID, x.Amount, x.Type, x.Date, x.Category, source, x.NeedsReview)
		}
		// The summary rows are the hand-computed figures, not anything the reconciler calculated.
		for _, m := range user.Months {
			db.exec(`INSERT INTO analytics.monthly_summary (user_id, month, income, gross_expenses, refunds, expenses,
				net_cash_flow, savings_rate, transaction_count) VALUES ($1, $2, $3::text::numeric, $4::text::numeric,
				$5::text::numeric, $6::text::numeric, $7::text::numeric, $8::text::numeric, $9)`,
				user.ID, m.Month, m.Income, m.GrossExpenses, m.Refunds, m.Expenses, m.NetCashFlow, m.SavingsRate,
				m.TransactionCount)
		}
	}
}

func (db *ledgerDB) run(options checks.Options) checks.Outcome {
	db.t.Helper()
	if options.OutboxMaxAge == 0 {
		options.OutboxMaxAge = 15 * time.Minute
	}
	outcome, err := checks.Run(context.Background(), db.reconciler, options)
	if err != nil {
		db.t.Fatal(err)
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
	o := newLedger(t).run(checks.Options{})
	expectFailing(t, o)
	if len(o.Checks) != 6 || o.MonthsCompared != 11 || o.MonthsDeferred != 0 {
		t.Fatalf("checks %d, compared %d, deferred %d", len(o.Checks), o.MonthsCompared, o.MonthsDeferred)
	}
}

func TestTheRoleCanOnlyRead(t *testing.T) {
	db := newLedger(t)
	ctx := context.Background()
	// Neither setting may help: permission, not a session flag, is what stops writes.
	for _, sql := range []string{"SET default_transaction_read_only = off", "SET app.bypass_rls = 'on'"} {
		if _, err := db.reconciler.Exec(ctx, sql); err != nil {
			t.Fatal(err)
		}
	}
	for _, sql := range []string{
		"INSERT INTO transactions (id) VALUES ('x')", "UPDATE transactions SET amount = 1", "DELETE FROM transactions",
		"INSERT INTO analytics.monthly_summary (user_id) VALUES ('x')", "UPDATE analytics.monthly_summary SET income = 0",
		"DELETE FROM analytics.monthly_summary", "UPDATE upload_jobs SET total_rows = 0", "DELETE FROM event_outbox",
		"SELECT * FROM users", "SELECT * FROM loans", "TRUNCATE transactions",
	} {
		_, err := db.reconciler.Exec(ctx, sql)
		var refused *pgconn.PgError
		if !errors.As(err, &refused) || refused.Code != "42501" {
			t.Errorf("%s: want permission denied, got %v", sql, err)
		}
	}
}

func TestARoleThatWouldSeeNothingIsAnErrorNotAPass(t *testing.T) {
	db := newLedger(t)
	db.exec("DROP ROLE IF EXISTS blind_observer")
	db.exec("CREATE ROLE blind_observer LOGIN PASSWORD '" + testPassword + "'")
	db.exec("GRANT SELECT ON transactions, upload_jobs, event_outbox TO blind_observer")
	db.exec("GRANT USAGE ON SCHEMA analytics TO blind_observer")
	db.exec("GRANT SELECT ON analytics.monthly_summary TO blind_observer")
	t.Cleanup(func() {
		db.exec("DROP OWNED BY blind_observer")
		db.exec("DROP ROLE blind_observer")
	})
	blind := connect(t, dsn("blind_observer", testPassword, db.name))
	if o, err := checks.Run(context.Background(), blind, checks.Options{OutboxMaxAge: time.Minute}); err == nil {
		t.Fatalf("row-level security hides every row from this role, yet the run reported %+v", o)
	}
}

func TestAMissingReadPolicyIsAnErrorNotAPass(t *testing.T) {
	db := newLedger(t)
	db.exec("DROP POLICY reconciler_read ON analytics.monthly_summary")
	db.exec("DROP POLICY reconciler_read ON transactions")
	if o, err := checks.Run(context.Background(), db.reconciler, checks.Options{OutboxMaxAge: time.Minute}); err == nil {
		t.Fatalf("without the policy nothing is visible, yet the run reported %+v", o)
	}
}

func TestOnePaisaIsReportedWithUserMonthAndDelta(t *testing.T) {
	db := newLedger(t)
	db.exec("UPDATE analytics.monthly_summary SET income = income + 0.01 WHERE user_id = 'golden-a' AND month = '2026-02'")

	o := db.run(checks.Options{})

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
			db := newLedger(t)
			db.exec("UPDATE analytics.monthly_summary SET " + column + " = " + change + " WHERE user_id = 'golden-a' AND month = '2026-03'")
			r := result(t, db.run(checks.Options{}), checks.MonthlySummary)
			if r.Violations != 1 || r.Samples[0].Field != column {
				t.Fatalf("%+v", r)
			}
		})
	}
}

func TestMissingAndLeftOverSummaryRowsAreReported(t *testing.T) {
	db := newLedger(t)
	db.exec("DELETE FROM analytics.monthly_summary WHERE user_id = 'golden-b' AND month = '2026-01'") // all zeros
	db.exec(`INSERT INTO analytics.monthly_summary (user_id, month, income, gross_expenses, refunds, expenses,
		net_cash_flow, transaction_count) VALUES ('golden-b', '2019-01', 1, 0, 0, 0, 1, 1)`)

	r := result(t, db.run(checks.Options{}), checks.MonthlySummary)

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

func (db *ledgerDB) pendingEvent(user, month string, age time.Duration) {
	db.t.Helper()
	db.exec(`INSERT INTO event_outbox (id, aggregate_type, aggregate_id, event_type, schema_version, tenant, occurred_at,
		payload, attempts) VALUES (gen_random_uuid(), 'ledger', 'synthetic', 'com.finguard.ledger.period_changed', 1,
		'user:' || $1::text, now() - make_interval(secs => $3),
		jsonb_build_object('data', jsonb_build_object('affectedMonths', jsonb_build_array($2::text))), 0)`,
		user, month, age.Seconds())
}

func TestAMonthStillBeingProcessedIsDeferredNotFailed(t *testing.T) {
	db := newLedger(t)
	db.exec("UPDATE analytics.monthly_summary SET income = 0 WHERE user_id = 'golden-a' AND month = '2026-01'")
	db.pendingEvent("golden-a", "2026-01", time.Second)

	o := db.run(checks.Options{})

	expectFailing(t, o)
	if o.MonthsDeferred != 1 || o.MonthsCompared != 10 {
		t.Fatalf("deferred %d, compared %d", o.MonthsDeferred, o.MonthsCompared)
	}
}

func TestAnEventPendingTooLongNoLongerHidesItsMonth(t *testing.T) {
	db := newLedger(t)
	db.exec("UPDATE analytics.monthly_summary SET income = 0 WHERE user_id = 'golden-a' AND month = '2026-01'")
	db.pendingEvent("golden-a", "2026-01", 2*time.Hour)

	o := db.run(checks.Options{})

	expectFailing(t, o, checks.MonthlySummary, checks.OutboxLag)
}

func TestEachInvariantReportsItsOwnFault(t *testing.T) {
	t.Run("import row counts", func(t *testing.T) {
		db := newLedger(t)
		insert := `INSERT INTO upload_jobs (id, user_id, bank_name, original_filename, status, total_rows, rows_processed,
			duplicate_rows, rejected_rows, skipped_rows, classification_status, classified_rows, created_at)
			VALUES ($1, 'golden-a', 'HDFC', 'synthetic.csv', $2, $3, 3, 1, 1, 0, 'NOT_ATTEMPTED', 0, now())`
		db.exec(insert, "adds-up", "COMPLETED", 5)
		db.exec(insert, "still-running", "PROCESSING", 99)
		expectFailing(t, db.run(checks.Options{}))
		db.exec(insert, "one-short", "COMPLETED", 6)

		o := db.run(checks.Options{})

		expectFailing(t, o, checks.ImportRowCounts)
		if s := result(t, o, checks.ImportRowCounts).Samples; len(s) != 1 || s[0].Field != "job one-short" || s[0].Expected != "6" || s[0].Actual != "5" {
			t.Fatalf("%+v", s)
		}
	})
	t.Run("category against direction", func(t *testing.T) {
		db := newLedger(t)
		// A card payment on money coming in. It counts like the transfer it replaces, so only this check objects.
		db.exec("UPDATE transactions SET category = 'CARD_PAYMENTS' WHERE id = 'golden-b-01'")

		o := db.run(checks.Options{})

		expectFailing(t, o, checks.CategoryDirection)
	})
	t.Run("fingerprints", func(t *testing.T) {
		db := newLedger(t)
		db.exec("DROP INDEX uq_transactions_user_fingerprint")
		db.exec("UPDATE transactions SET fingerprint = 'same' WHERE id IN ('golden-a-00', 'golden-a-01')")
		expectFailing(t, db.run(checks.Options{}), checks.FingerprintUniqueness)
	})
	t.Run("amount scale", func(t *testing.T) {
		db := newLedger(t)
		db.exec("ALTER TABLE transactions ALTER COLUMN amount TYPE numeric(38,4)")
		db.exec("UPDATE transactions SET amount = 80.0050 WHERE id = 'golden-b-02'")
		// The month cannot be added up exactly any more, so both checks object.
		expectFailing(t, db.run(checks.Options{}), checks.AmountScale, checks.MonthlySummary)
	})
	t.Run("outbox", func(t *testing.T) {
		db := newLedger(t)
		db.pendingEvent("golden-a", "2020-01", time.Hour)
		expectFailing(t, db.run(checks.Options{}), checks.OutboxLag)
	})
}

func TestTheSelectorLimitsWhatIsCompared(t *testing.T) {
	db := newLedger(t)
	db.exec("UPDATE analytics.monthly_summary SET income = income + 1 WHERE user_id = 'golden-a' AND month = '2026-02'")

	if o := db.run(checks.Options{User: "golden-b"}); len(failing(o)) != 0 || o.MonthsCompared != 6 {
		t.Fatalf("%+v", o)
	}
	if o := db.run(checks.Options{Month: "2026-01"}); len(failing(o)) != 0 || o.MonthsCompared != 2 {
		t.Fatalf("%+v", o)
	}
	expectFailing(t, db.run(checks.Options{User: "golden-a", Month: "2026-02"}), checks.MonthlySummary)
}

func TestAllReadsSeeOneSnapshotAndWriteNothing(t *testing.T) {
	db := newLedger(t)
	db.run(checks.Options{})
	var isolation, readOnly string
	// The run leaves the connection idle and usable, outside any transaction.
	err := db.reconciler.QueryRow(context.Background(),
		"SELECT current_setting('transaction_isolation'), current_setting('transaction_read_only')").Scan(&isolation, &readOnly)
	if err != nil || isolation != "read committed" || readOnly != "off" {
		t.Fatal(isolation, readOnly, err)
	}
}
