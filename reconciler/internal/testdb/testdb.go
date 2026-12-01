// Package testdb is the PostgreSQL harness of the integration tests. Only test files import it.
package testdb

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/testcontainers/testcontainers-go"
	"github.com/testcontainers/testcontainers-go/wait"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/golden"
)

// Tests run two directories below the module root, three below the repository.
const repo = "../../../"

// Password is the login set for the test roles; it exists only inside the throwaway test server.
const Password = "reconciler-test-only"

var (
	address   string // host:port of the test server
	databases atomic.Int64
	once      sync.Once
	server    testcontainers.Container
	startErr  error
)

// Main runs the tests and removes the database server if one was started. Call it from TestMain.
func Main(m *testing.M) int {
	defer func() { _ = testcontainers.TerminateContainer(server) }()
	return m.Run()
}

// start boots one PostgreSQL 18 server for the package and builds the schema from the application's own migrations. It
// runs on first use, so tests that need no database, and fuzzing workers, never touch Docker.
func start() error {
	ctx := context.Background()
	var err error
	server, err = testcontainers.Run(ctx, "postgres:18",
		testcontainers.WithEnv(map[string]string{"POSTGRES_PASSWORD": "postgres"}),
		testcontainers.WithExposedPorts("5432/tcp"),
		testcontainers.WithWaitStrategy(wait.ForLog("database system is ready to accept connections").
			WithOccurrence(2).WithStartupTimeout(90*time.Second)))
	if err != nil {
		return fmt.Errorf("cannot start PostgreSQL: %w", err)
	}
	if address, err = server.PortEndpoint(ctx, "5432/tcp", ""); err != nil {
		return err
	}
	if err := buildTemplate(ctx); err != nil {
		return fmt.Errorf("cannot build the schema: %w", err)
	}
	return nil
}

func url(user, password, database string) string {
	return fmt.Sprintf("postgres://%s:%s@%s/%s?sslmode=disable", user, password, address, database)
}

func buildTemplate(ctx context.Context) error {
	admin, err := pgx.Connect(ctx, url("postgres", "postgres", "postgres"))
	if err != nil {
		return err
	}
	defer admin.Close(ctx)
	if _, err := admin.Exec(ctx, "CREATE DATABASE template_ledger"); err != nil {
		return err
	}
	db, err := pgx.Connect(ctx, url("postgres", "postgres", "template_ledger"))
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
	_, err = db.Exec(ctx, "ALTER ROLE finguard_reconciler LOGIN PASSWORD '"+Password+"'")
	return err
}

// Ledger is a fresh database holding the golden ledger and its hand-computed summary. Admin writes to it; Reconciler is
// the connection under test.
type Ledger struct {
	t          *testing.T
	Name       string
	admin      *pgx.Conn
	Reconciler *pgx.Conn
}

// New copies the template database for one test.
func New(t *testing.T) *Ledger {
	t.Helper()
	if once.Do(func() { startErr = start() }); startErr != nil {
		t.Fatal(startErr)
	}
	ctx := context.Background()
	name := fmt.Sprintf("ledger_%d", databases.Add(1))
	admin := Connect(t, url("postgres", "postgres", "postgres"))
	if _, err := admin.Exec(ctx, "CREATE DATABASE "+name+" TEMPLATE template_ledger"); err != nil {
		t.Fatal(err)
	}
	db := &Ledger{t: t, Name: name, admin: Connect(t, url("postgres", "postgres", name))}
	db.Reconciler = Connect(t, db.URL("finguard_reconciler"))
	db.seedGolden()
	return db
}

// Connect opens a connection that is closed when the test ends.
func Connect(t *testing.T, connection string) *pgx.Conn {
	t.Helper()
	conn, err := pgx.Connect(context.Background(), connection)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close(context.Background()) })
	return conn
}

// URL is the connection string of a test role (password Password) for this database.
func (db *Ledger) URL(user string) string { return url(user, Password, db.Name) }

// Exec runs a statement as the administrator and fails the test if it is refused.
func (db *Ledger) Exec(sql string, args ...any) {
	db.t.Helper()
	if _, err := db.admin.Exec(context.Background(), sql, args...); err != nil {
		db.t.Fatalf("%s: %v", sql, err)
	}
}

func (db *Ledger) seedGolden() {
	db.t.Helper()
	data, err := golden.Load(repo + "contracts/golden/ledger-golden.json")
	if err != nil {
		db.t.Fatal(err)
	}
	for _, user := range data.Users {
		if user.Invalid {
			continue
		}
		db.Exec("INSERT INTO users (id, name, email, password, created_at) VALUES ($1::text, 'Synthetic', $1::text || '@example.com', 'x', now())", user.ID)
		for i, x := range user.Transactions {
			source := "USER"
			if x.Category == nil {
				source = "NONE"
			}
			db.Exec(`INSERT INTO transactions (id, user_id, title, amount, type, source, txn_date, category, category_source,
				category_needs_review, fingerprint, created_at)
				VALUES ($1, $2, 'synthetic', $3::text::numeric, $4, 'MANUAL', $5::text::date, $6, $7, $8, $1, now())`,
				fmt.Sprintf("%s-%02d", user.ID, i), user.ID, x.Amount, x.Type, x.Date, x.Category, source, x.NeedsReview)
		}
		// The summary rows are the hand-computed figures, not anything the reconciler calculated.
		for _, m := range user.Months {
			db.Exec(`INSERT INTO analytics.monthly_summary (user_id, month, income, gross_expenses, refunds, expenses,
				net_cash_flow, savings_rate, transaction_count) VALUES ($1, $2, $3::text::numeric, $4::text::numeric,
				$5::text::numeric, $6::text::numeric, $7::text::numeric, $8::text::numeric, $9)`,
				user.ID, m.Month, m.Income, m.GrossExpenses, m.Refunds, m.Expenses, m.NetCashFlow, m.SavingsRate,
				m.TransactionCount)
		}
	}
}

// PendingEvent stores an unpublished ledger event of the given age.
func (db *Ledger) PendingEvent(user, month string, age time.Duration) {
	db.t.Helper()
	db.Exec(`INSERT INTO event_outbox (id, aggregate_type, aggregate_id, event_type, schema_version, tenant, occurred_at,
		payload, attempts) VALUES (gen_random_uuid(), 'ledger', 'synthetic', 'com.finguard.ledger.period_changed', 1,
		'user:' || $1::text, now() - make_interval(secs => $3),
		jsonb_build_object('data', jsonb_build_object('affectedMonths', jsonb_build_array($2::text))), 0)`,
		user, month, age.Seconds())
}
