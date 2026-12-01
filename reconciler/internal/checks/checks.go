// Package checks runs the reconciliation checks of 04 §6 against one consistent, read-only view of the database.
package checks

import (
	"context"
	"encoding/json"
	"fmt"
	"math/big"
	"slices"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/ledger"
)

// Names of the checks, as they appear in reports and metrics.
const (
	MonthlySummary        = "monthly_summary"
	ImportRowCounts       = "import_row_counts"
	CategoryDirection     = "category_direction"
	FingerprintUniqueness = "fingerprint_uniqueness"
	OutboxLag             = "outbox_lag"
	AmountScale           = "amount_scale"
)

// maxSamples bounds the report; violations are always counted in full.
const maxSamples = 20

// Options select what is compared. Empty User and Month mean everything.
type Options struct {
	User         string
	Month        string // YYYY-MM
	OutboxMaxAge time.Duration
}

// Sample is one difference. It carries identifiers and figures only, never a title or a note.
type Sample struct {
	User     string `json:"user,omitempty"`
	Month    string `json:"month,omitempty"`
	Field    string `json:"field"`
	Expected string `json:"expected"`
	Actual   string `json:"actual"`
	Delta    string `json:"delta,omitempty"`
}

// Result is one check. Delta is the summed absolute money difference in hundredths; zero for checks without money.
type Result struct {
	Name       string
	Violations int
	Delta      *big.Int
	Samples    []Sample
}

// Outcome is a whole run.
type Outcome struct {
	Checks         []Result
	MonthsCompared int
	MonthsDeferred int
}

func (r *Result) add(s Sample) {
	r.Violations++
	if len(r.Samples) < maxSamples {
		r.Samples = append(r.Samples, s)
	}
}

type run struct {
	ctx     context.Context
	tx      pgx.Tx
	options Options
}

// Run performs every check inside one REPEATABLE READ, read-only transaction. An error means the checks could not be
// carried out; it is never a statement about the data.
func Run(ctx context.Context, conn *pgx.Conn, options Options) (Outcome, error) {
	var outcome Outcome
	tx, err := conn.BeginTx(ctx, pgx.TxOptions{IsoLevel: pgx.RepeatableRead, AccessMode: pgx.ReadOnly})
	if err != nil {
		return outcome, err
	}
	defer func() { _ = tx.Rollback(context.WithoutCancel(ctx)) }()
	r := run{ctx: ctx, tx: tx, options: options}
	if err := r.requireFullVisibility(); err != nil {
		return outcome, err
	}
	monthly, compared, deferred, err := r.monthlySummary()
	if err != nil {
		return outcome, fmt.Errorf("%s: %w", MonthlySummary, err)
	}
	outcome = Outcome{Checks: []Result{monthly}, MonthsCompared: compared, MonthsDeferred: deferred}
	for _, check := range []struct {
		name string
		run  func(*Result) error
	}{
		{ImportRowCounts, r.importRowCounts},
		{CategoryDirection, r.categoryDirection},
		{FingerprintUniqueness, r.fingerprintUniqueness},
		{OutboxLag, r.outboxLag},
		{AmountScale, r.amountScale},
	} {
		result := Result{Name: check.name, Delta: new(big.Int)}
		if err := check.run(&result); err != nil {
			return Outcome{}, fmt.Errorf("%s: %w", check.name, err)
		}
		outcome.Checks = append(outcome.Checks, result)
	}
	return outcome, nil
}

// Row-level security hides rows silently. A run that sees nothing would compare nothing with nothing and pass, so the
// role must either be exempt from row-level security, or be the reconciler role with a read policy on every table it
// reads that has row-level security switched on.
func (r run) requireFullVisibility() error {
	var visible bool
	err := r.tx.QueryRow(r.ctx, `
		SELECT (SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = current_user)
		    OR (current_user = 'finguard_reconciler'
		        AND NOT EXISTS (
		            SELECT FROM pg_class c
		            WHERE c.oid IN ('public.transactions'::regclass, 'public.upload_jobs'::regclass,
		                            'public.event_outbox'::regclass, 'analytics.monthly_summary'::regclass)
		              AND c.relrowsecurity
		              AND NOT EXISTS (SELECT FROM pg_policy p WHERE p.polrelid = c.oid AND p.polname = 'reconciler_read')))`,
	).Scan(&visible)
	if err != nil {
		return err
	}
	if !visible {
		return fmt.Errorf("this role cannot see every row: connect as finguard_reconciler with the V14 read policies applied")
	}
	return nil
}

type monthKey struct{ user, month string }

type storedMonth struct {
	money [5]string // income, gross_expenses, refunds, expenses, net_cash_flow
	rate  *string
	count int
}

var moneyFields = [5]string{"income", "gross_expenses", "refunds", "expenses", "net_cash_flow"}

// Months named by an event that is still waiting, and has not been waiting too long, are in flight: the summary may
// legitimately lag behind the ledger for them.
func (r run) inFlight() (map[monthKey]bool, error) {
	rows, err := r.tx.Query(r.ctx, `
		SELECT tenant, coalesce((payload -> 'data' -> 'affectedMonths')::text, '[]') FROM event_outbox
		WHERE published_at IS NULL AND event_type = 'com.finguard.ledger.period_changed'
		  AND starts_with(tenant, 'user:') AND occurred_at >= now() - make_interval(secs => $1)`,
		r.options.OutboxMaxAge.Seconds())
	if err != nil {
		return nil, err
	}
	deferred := map[monthKey]bool{}
	var tenant, months string
	_, err = pgx.ForEachRow(rows, []any{&tenant, &months}, func() error {
		var list []string
		if err := json.Unmarshal([]byte(months), &list); err != nil {
			return fmt.Errorf("event for %s has unreadable affectedMonths", tenant)
		}
		for _, month := range list {
			deferred[monthKey{tenant[len("user:"):], month}] = true
		}
		return nil
	})
	return deferred, err
}

func (r run) selected(k monthKey) bool {
	return (r.options.User == "" || k.user == r.options.User) && (r.options.Month == "" || k.month == r.options.Month)
}

func (r run) storedMonths() (map[monthKey]storedMonth, error) {
	rows, err := r.tx.Query(r.ctx, `
		SELECT user_id, month, income::text, gross_expenses::text, refunds::text, expenses::text, net_cash_flow::text,
		       savings_rate::text, transaction_count
		FROM analytics.monthly_summary
		WHERE ($1 = '' OR user_id = $1) AND ($2 = '' OR month = $2)`, r.options.User, r.options.Month)
	if err != nil {
		return nil, err
	}
	stored := map[monthKey]storedMonth{}
	var k monthKey
	var s storedMonth
	_, err = pgx.ForEachRow(rows, []any{&k.user, &k.month, &s.money[0], &s.money[1], &s.money[2], &s.money[3],
		&s.money[4], &s.rate, &s.count}, func() error {
		stored[k] = s
		return nil
	})
	return stored, err
}

func (r run) monthlySummary() (Result, int, int, error) {
	result := Result{Name: MonthlySummary, Delta: new(big.Int)}
	deferred, err := r.inFlight()
	if err != nil {
		return result, 0, 0, err
	}
	stored, err := r.storedMonths()
	if err != nil {
		return result, 0, 0, err
	}
	compared, skipped := 0, map[monthKey]bool{}
	compare := func(k monthKey, entries []ledger.Entry, unreadable string) error {
		have, found := stored[k]
		delete(stored, k)
		if deferred[k] {
			skipped[k] = true
			return nil
		}
		compared++
		if unreadable != "" {
			result.add(Sample{User: k.user, Month: k.month, Field: "amount", Expected: "at most two decimals", Actual: unreadable})
			return nil
		}
		return compareMonth(&result, k, ledger.Compute(entries), have, found)
	}

	rows, err := r.tx.Query(r.ctx, `
		SELECT user_id, to_char(txn_date, 'YYYY-MM'), type, amount::text, coalesce(category, ''), category_needs_review
		FROM transactions
		WHERE ($1 = '' OR user_id = $1) AND ($2 = '' OR to_char(txn_date, 'YYYY-MM') = $2)
		ORDER BY user_id, 2`, r.options.User, r.options.Month)
	if err != nil {
		return result, 0, 0, err
	}
	// Rows arrive grouped by user and month, so only one month is held in memory at a time.
	var k, current monthKey
	var entry ledger.Entry
	var amount, unreadable string
	var entries []ledger.Entry
	_, err = pgx.ForEachRow(rows, []any{&k.user, &k.month, &entry.Type, &amount, &entry.Category, &entry.NeedsReview},
		func() error {
			if k != current && current != (monthKey{}) {
				if err := compare(current, entries, unreadable); err != nil {
					return err
				}
				entries, unreadable = entries[:0], ""
			}
			current = k
			value, err := ledger.ParseHundredths(amount)
			if err != nil {
				unreadable = amount
				return nil
			}
			entry.Amount = value
			entries = append(entries, entry)
			return nil
		})
	if err != nil {
		return result, 0, 0, err
	}
	if current != (monthKey{}) {
		if err := compare(current, entries, unreadable); err != nil {
			return result, 0, 0, err
		}
	}
	// What is left has a summary row but no ledger rows.
	leftOver := make([]monthKey, 0, len(stored))
	for k := range stored {
		leftOver = append(leftOver, k)
	}
	slices.SortFunc(leftOver, func(a, b monthKey) int {
		if a.user != b.user {
			return slices.Compare([]string{a.user}, []string{b.user})
		}
		return slices.Compare([]string{a.month}, []string{b.month})
	})
	for _, k := range leftOver {
		if !r.selected(k) {
			continue
		}
		if deferred[k] {
			skipped[k] = true
			continue
		}
		compared++
		delta, err := magnitude(stored[k].money)
		if err != nil {
			return result, 0, 0, err
		}
		result.Delta.Add(result.Delta, delta)
		result.add(Sample{User: k.user, Month: k.month, Field: "row", Expected: "no row", Actual: "row",
			Delta: ledger.FormatHundredths(delta)})
	}
	return result, compared, len(skipped), nil
}

func compareMonth(result *Result, k monthKey, want ledger.Figures, have storedMonth, found bool) error {
	expected := [5]*big.Int{want.Income, want.GrossExpenses, want.Refunds, want.Expenses, want.NetCashFlow}
	if !found {
		total := new(big.Int)
		for _, value := range expected {
			total.Add(total, new(big.Int).Abs(value))
		}
		result.Delta.Add(result.Delta, total)
		result.add(Sample{User: k.user, Month: k.month, Field: "row", Expected: "row", Actual: "no row",
			Delta: ledger.FormatHundredths(total)})
		return nil
	}
	for i, field := range moneyFields {
		actual, err := ledger.ParseHundredths(have.money[i])
		if err != nil {
			return fmt.Errorf("summary %s of %s %s: %w", field, k.user, k.month, err)
		}
		if difference := new(big.Int).Abs(new(big.Int).Sub(actual, expected[i])); difference.Sign() != 0 {
			result.Delta.Add(result.Delta, difference)
			result.add(Sample{User: k.user, Month: k.month, Field: field, Expected: ledger.FormatHundredths(expected[i]),
				Actual: ledger.FormatHundredths(actual), Delta: ledger.FormatHundredths(difference)})
		}
	}
	wantRate, haveRate := "none", "none"
	if want.SavingsRate != nil {
		wantRate = ledger.FormatHundredths(want.SavingsRate)
	}
	if have.rate != nil {
		value, err := ledger.ParseHundredths(*have.rate)
		if err != nil {
			return fmt.Errorf("summary savings_rate of %s %s: %w", k.user, k.month, err)
		}
		haveRate = ledger.FormatHundredths(value)
	}
	if wantRate != haveRate {
		result.add(Sample{User: k.user, Month: k.month, Field: "savings_rate", Expected: wantRate, Actual: haveRate})
	}
	if want.Count != have.count {
		result.add(Sample{User: k.user, Month: k.month, Field: "transaction_count", Expected: strconv.Itoa(want.Count),
			Actual: strconv.Itoa(have.count)})
	}
	return nil
}

func magnitude(money [5]string) (*big.Int, error) {
	total := new(big.Int)
	for _, text := range money {
		value, err := ledger.ParseHundredths(text)
		if err != nil {
			return nil, err
		}
		total.Add(total, value.Abs(value))
	}
	return total, nil
}

// Only finished imports have final counts. A completed job with no total is itself a fault.
func (r run) importRowCounts(result *Result) error {
	rows, err := r.tx.Query(r.ctx, `
		SELECT id, user_id, coalesce(total_rows::text, 'none'),
		       coalesce(rows_processed, 0) + coalesce(duplicate_rows, 0) + rejected_rows + skipped_rows
		FROM upload_jobs
		WHERE status = 'COMPLETED' AND ($1 = '' OR user_id = $1)
		  AND total_rows IS DISTINCT FROM
		      coalesce(rows_processed, 0) + coalesce(duplicate_rows, 0) + rejected_rows + skipped_rows
		ORDER BY id`, r.options.User)
	if err != nil {
		return err
	}
	var id, user, total string
	var counted int64
	_, err = pgx.ForEachRow(rows, []any{&id, &user, &total, &counted}, func() error {
		result.add(Sample{User: user, Field: "job " + id, Expected: total, Actual: strconv.FormatInt(counted, 10)})
		return nil
	})
	return err
}

func (r run) categoryDirection(result *Result) error {
	rows, err := r.tx.Query(r.ctx, `
		SELECT user_id, to_char(txn_date, 'YYYY-MM'), type, category, count(*)
		FROM transactions
		WHERE category IS NOT NULL AND ($1 = '' OR user_id = $1) AND ($2 = '' OR to_char(txn_date, 'YYYY-MM') = $2)
		GROUP BY 1, 2, 3, 4 ORDER BY 1, 2, 3, 4`, r.options.User, r.options.Month)
	if err != nil {
		return err
	}
	var user, month, direction, category string
	var count int
	_, err = pgx.ForEachRow(rows, []any{&user, &month, &direction, &category, &count}, func() error {
		if c, known := ledger.Categories[category]; !known || !slices.Contains(c.Types, direction) {
			result.add(Sample{User: user, Month: month, Field: category + " on " + direction, Expected: "no rows",
				Actual: strconv.Itoa(count) + " rows"})
			result.Violations += count - 1 // one sample, every row counted
		}
		return nil
	})
	return err
}

func (r run) fingerprintUniqueness(result *Result) error {
	rows, err := r.tx.Query(r.ctx, `
		SELECT user_id, count(*) FROM transactions
		WHERE fingerprint IS NOT NULL AND ($1 = '' OR user_id = $1)
		GROUP BY user_id, fingerprint HAVING count(*) > 1 ORDER BY 1`, r.options.User)
	if err != nil {
		return err
	}
	var user string
	var count int
	_, err = pgx.ForEachRow(rows, []any{&user, &count}, func() error {
		result.add(Sample{User: user, Field: "fingerprint", Expected: "1 row", Actual: strconv.Itoa(count) + " rows"})
		return nil
	})
	return err
}

func (r run) outboxLag(result *Result) error {
	rows, err := r.tx.Query(r.ctx, `
		SELECT id::text, coalesce(tenant, ''), to_char(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
		FROM event_outbox
		WHERE published_at IS NULL AND occurred_at < now() - make_interval(secs => $1)
		  AND ($2 = '' OR tenant = 'user:' || $2)
		ORDER BY occurred_at, id`, r.options.OutboxMaxAge.Seconds(), r.options.User)
	if err != nil {
		return err
	}
	var id, tenant, occurred string
	_, err = pgx.ForEachRow(rows, []any{&id, &tenant, &occurred}, func() error {
		result.add(Sample{User: trimUser(tenant), Field: "event " + id,
			Expected: "published within " + r.options.OutboxMaxAge.String(), Actual: "pending since " + occurred})
		return nil
	})
	return err
}

func trimUser(tenant string) string {
	if len(tenant) > len("user:") && tenant[:len("user:")] == "user:" {
		return tenant[len("user:"):]
	}
	return tenant
}

func (r run) amountScale(result *Result) error {
	rows, err := r.tx.Query(r.ctx, `
		SELECT user_id, to_char(txn_date, 'YYYY-MM'), id, amount::text FROM transactions
		WHERE amount <> round(amount, 2)
		  AND ($1 = '' OR user_id = $1) AND ($2 = '' OR to_char(txn_date, 'YYYY-MM') = $2)
		ORDER BY id`, r.options.User, r.options.Month)
	if err != nil {
		return err
	}
	var user, month, id, amount string
	_, err = pgx.ForEachRow(rows, []any{&user, &month, &id, &amount}, func() error {
		result.add(Sample{User: user, Month: month, Field: "transaction " + id, Expected: "at most two decimals", Actual: amount})
		return nil
	})
	return err
}
