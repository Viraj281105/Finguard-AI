package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/report"
	"github.com/Viraj281105/Finguard-AI/reconciler/internal/testdb"
)

func TestMain(m *testing.M) { os.Exit(testdb.Main(m)) }

type result struct {
	code    int
	output  string
	report  report.Report
	metrics string
}

func execute(t *testing.T, dsn string, args ...string) result {
	t.Helper()
	dir := t.TempDir()
	return executeIn(t, dir, dsn, args...)
}

func executeIn(t *testing.T, dir, dsn string, args ...string) result {
	t.Helper()
	reportPath, metricsPath := filepath.Join(dir, "report.json"), filepath.Join(dir, "reconcile.prom")
	var output bytes.Buffer
	environment := func(name string) string {
		if name == "FINGUARD_RECONCILER_DSN" {
			return dsn
		}
		return ""
	}
	r := result{code: run(context.Background(),
		append([]string{"-report", reportPath, "-metrics", metricsPath}, args...), environment, &output)}
	r.output = output.String()
	if raw, err := os.ReadFile(reportPath); err == nil {
		if err := json.Unmarshal(raw, &r.report); err != nil {
			t.Fatal(err)
		}
	}
	raw, _ := os.ReadFile(metricsPath)
	r.metrics = string(raw)
	return r
}

func TestACleanLedgerExitsZero(t *testing.T) {
	db := testdb.New(t)
	r := execute(t, db.URL("finguard_reconciler"))
	if r.code != 0 || r.report.Status != "pass" || r.report.MonthsCompared != 11 || len(r.report.Checks) != 6 ||
		!strings.Contains(r.metrics, "finguard_reconcile_ok 1\n") {
		t.Fatalf("%d\n%s\n%+v", r.code, r.output, r.report)
	}
}

func TestADifferenceExitsOneAndNamesIt(t *testing.T) {
	db := testdb.New(t)
	db.Exec("UPDATE analytics.monthly_summary SET refunds = refunds + 0.01 WHERE user_id = 'golden-a' AND month = '2026-04'")

	r := execute(t, db.URL("finguard_reconciler"))

	if r.code != 1 || r.report.Status != "fail" || !strings.Contains(r.metrics, "finguard_reconcile_ok 0\n") {
		t.Fatalf("%d\n%s\n%+v", r.code, r.output, r.report)
	}
	s := r.report.Checks[0].Samples
	if len(s) != 1 || s[0].User != "golden-a" || s[0].Month != "2026-04" || s[0].Delta != "0.01" {
		t.Fatalf("%+v", s)
	}
	if !strings.Contains(r.output, "monthly_summary") || !strings.Contains(r.output, "golden-a 2026-04") {
		t.Fatal(r.output)
	}
}

func TestASelectorThatMatchesNothingIsNotAPass(t *testing.T) {
	db := testdb.New(t)
	for _, args := range [][]string{{"-user", "nobody"}, {"-month", "1999-01"}} {
		r := execute(t, db.URL("finguard_reconciler"), args...)
		if r.code != 2 || r.report.Status != "error" {
			t.Errorf("%v: exit %d, %+v", args, r.code, r.report)
		}
	}
	if r := execute(t, db.URL("finguard_reconciler"), "-user", "golden-b", "-month", "2026-03"); r.code != 0 ||
		r.report.MonthsCompared != 1 || r.report.Selector.User != "golden-b" {
		t.Fatalf("%d %+v", r.code, r.report)
	}
}

func TestARunThatCannotHappenExitsTwoWithoutLeakingThePassword(t *testing.T) {
	const secret = "hunter2-very-secret"
	for name, dsn := range map[string]string{
		"no connection string": "",
		"unreadable":           "postgres://u:" + secret + "@%zz",
		"nothing listening":    "postgres://u:" + secret + "@127.0.0.1:1/ledger?sslmode=disable&connect_timeout=2",
	} {
		t.Run(name, func(t *testing.T) {
			dir := t.TempDir()
			// A passing report from an earlier run must not survive.
			if err := os.WriteFile(filepath.Join(dir, "report.json"), []byte(`{"status":"pass"}`), 0o600); err != nil {
				t.Fatal(err)
			}
			r := executeIn(t, dir, dsn)
			if r.code != 2 || r.report.Status != "error" || r.report.Error == "" ||
				!strings.Contains(r.metrics, "finguard_reconcile_ok 0\n") {
				t.Fatalf("%d\n%s\n%+v", r.code, r.output, r.report)
			}
			if everything := r.output + r.report.Error + r.metrics; strings.Contains(everything, secret) {
				t.Fatal("password leaked: " + everything)
			}
		})
	}
}

func TestAnUnwritableReportExitsTwo(t *testing.T) {
	db := testdb.New(t)
	environment := func(string) string { return db.URL("finguard_reconciler") }
	missing := filepath.Join(t.TempDir(), "no-such-directory", "report.json")
	if code := run(context.Background(), []string{"-report", missing}, environment, io.Discard); code != 2 {
		t.Fatal(code)
	}
}

func TestFlags(t *testing.T) {
	c, err := parse([]string{"-user", "u-1", "-month", "2026-12", "-outbox-max-age", "5m", "-timeout", "1m"}, io.Discard)
	if err != nil || c.options.User != "u-1" || c.options.Month != "2026-12" || c.options.OutboxMaxAge != 5*time.Minute ||
		c.timeout != time.Minute || c.report != "report.json" || c.metrics != "" {
		t.Fatalf("%+v %v", c, err)
	}
	if c, err := parse(nil, io.Discard); err != nil || c.options.OutboxMaxAge != 15*time.Minute || c.timeout != 10*time.Minute {
		t.Fatalf("%+v %v", c, err)
	}
	for _, args := range [][]string{
		{"-month", "2026-13"}, {"-month", "2026-1"}, {"-month", "2026-01-01"}, {"-outbox-max-age", "-1s"},
		{"-outbox-max-age", "0"}, {"-timeout", "0"}, {"-report", ""}, {"stray"}, {"-dsn", "x"}, {"-h"},
	} {
		if _, err := parse(args, io.Discard); err == nil {
			t.Errorf("%v accepted", args)
		}
	}
}

// Written out again on purpose: the test must not borrow the pattern it is judging.
var wantMonth = regexp.MustCompile(`^\d{4}-(0[1-9]|1[0-2])$`)

func FuzzParseFlags(f *testing.F) {
	f.Add("2026-01", "u-1", "15m")
	f.Add("2026-13", "", "-1s")
	f.Add("", "'; DROP TABLE x; --", "1h30m")
	f.Fuzz(func(t *testing.T, month, user, age string) {
		c, err := parse([]string{"-month", month, "-user", user, "-outbox-max-age", age}, io.Discard)
		if err != nil {
			return
		}
		if c.options.Month != "" && !wantMonth.MatchString(c.options.Month) {
			t.Fatalf("accepted month %q", c.options.Month)
		}
		if c.options.OutboxMaxAge <= 0 {
			t.Fatalf("accepted age %v from %q", c.options.OutboxMaxAge, age)
		}
	})
}

func TestAFindingIsReportedEvenIfTheSelectionHasNoMonth(t *testing.T) {
	db := testdb.New(t)
	db.PendingEvent("golden-z", "2020-01", time.Hour) // a stuck event of a user with no ledger rows at all

	r := execute(t, db.URL("finguard_reconciler"), "-user", "golden-z")

	if r.code != 1 || r.report.Status != "fail" {
		t.Fatalf("%d %+v", r.code, r.report)
	}
}
