// Package report writes a run as report.json (contracts/reconciliation/report.v1.json) and as Prometheus textfile
// metrics.
package report

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/checks"
	"github.com/Viraj281105/Finguard-AI/reconciler/internal/ledger"
)

// Status values of a report and of each check.
const (
	Pass  = "pass"
	Fail  = "fail"
	Error = "error"
)

// Selector records what the run was limited to; empty means the whole ledger.
type Selector struct {
	User  string `json:"user,omitempty"`
	Month string `json:"month,omitempty"`
}

// Check is one check's outcome.
type Check struct {
	Check      string          `json:"check"`
	Status     string          `json:"status"`
	Violations int             `json:"violations"`
	Delta      string          `json:"delta"`
	Samples    []checks.Sample `json:"samples"`
}

// Report is the content of report.json.
type Report struct {
	SchemaVersion  int      `json:"schemaVersion"`
	StartedAt      string   `json:"startedAt"`
	Status         string   `json:"status"`
	Error          string   `json:"error,omitempty"`
	Selector       Selector `json:"selector"`
	MonthsCompared int      `json:"monthsCompared"`
	MonthsDeferred int      `json:"monthsDeferred"`
	Checks         []Check  `json:"checks"`
}

func empty(options checks.Options, started time.Time) Report {
	return Report{SchemaVersion: 1, StartedAt: started.UTC().Format("2006-01-02T15:04:05Z"),
		Selector: Selector{User: options.User, Month: options.Month}, Checks: []Check{}}
}

// New describes a run that was carried out: it passes only if no check found anything.
func New(outcome checks.Outcome, options checks.Options, started time.Time) Report {
	r := empty(options, started)
	r.Status, r.MonthsCompared, r.MonthsDeferred = Pass, outcome.MonthsCompared, outcome.MonthsDeferred
	for _, c := range outcome.Checks {
		check := Check{Check: c.Name, Status: Pass, Violations: c.Violations, Delta: ledger.FormatHundredths(c.Delta),
			Samples: append([]checks.Sample{}, c.Samples...)}
		if c.Violations > 0 {
			check.Status, r.Status = Fail, Fail
		}
		r.Checks = append(r.Checks, check)
	}
	return r
}

// Failed describes a run that could not be carried out.
func Failed(reason string, options checks.Options, started time.Time) Report {
	r := empty(options, started)
	r.Status, r.Error = Error, reason
	return r
}

// Write stores the report. It names users, so only the owner may read it.
func (r Report) Write(path string) error {
	content, err := json.MarshalIndent(r, "", "  ")
	if err != nil {
		return err
	}
	return replace(path, append(content, '\n'), 0o600)
}

const lastSuccess = "finguard_reconcile_last_success_timestamp"

// WriteMetrics stores the textfile-collector file. The time of the last successful run over the whole ledger survives
// later failures, so an alert can tell how long it has been.
func (r Report) WriteMetrics(path string, now time.Time) error {
	var b strings.Builder
	gauge := func(name, help string) {
		fmt.Fprintf(&b, "# HELP %s %s\n# TYPE %s gauge\n", name, help, name)
	}
	value := func(name string, v any) { fmt.Fprintf(&b, "%s %v\n", name, v) }
	single := func(name, help string, v any) {
		gauge(name, help)
		value(name, v)
	}

	ok := 0
	if r.Status == Pass {
		ok = 1
	}
	single("finguard_reconcile_ok", "1 if the latest run found no difference, 0 if it found one or could not run.", ok)
	single("finguard_reconcile_last_run_timestamp", "Unix time of the latest run.", now.Unix())
	if ok == 1 && r.Selector == (Selector{}) {
		single(lastSuccess, "Unix time of the latest passing run over the whole ledger.", now.Unix())
	} else if previous := previousValue(path, lastSuccess); previous != "" {
		single(lastSuccess, "Unix time of the latest passing run over the whole ledger.", previous)
	}
	if r.Status != Error {
		single("finguard_reconcile_months_compared", "User-months compared in the latest run.", r.MonthsCompared)
		single("finguard_reconcile_months_deferred", "User-months skipped because an event was in flight.", r.MonthsDeferred)
		gauge("finguard_reconcile_delta_total", "Summed absolute money difference found by a check.")
		for _, c := range r.Checks {
			value(fmt.Sprintf("finguard_reconcile_delta_total{check=%q}", c.Check), c.Delta)
		}
		gauge("finguard_reconcile_violations", "Differences found by a check.")
		for _, c := range r.Checks {
			value(fmt.Sprintf("finguard_reconcile_violations{check=%q}", c.Check), c.Violations)
		}
	}
	return replace(path, []byte(b.String()), 0o644)
}

func previousValue(path, name string) string {
	file, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer file.Close()
	lines := bufio.NewScanner(file)
	for lines.Scan() {
		if value, found := strings.CutPrefix(lines.Text(), name+" "); found {
			return value
		}
	}
	return ""
}

// replace writes beside the target and renames over it, so a collector never reads half a file.
func replace(path string, content []byte, mode os.FileMode) error {
	file, err := os.CreateTemp(filepath.Dir(path), ".reconcile-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name()) // no effect once renamed
	_, err = file.Write(content)
	if err == nil {
		err = file.Chmod(mode)
	}
	if closeError := file.Close(); err == nil {
		err = closeError
	}
	if err != nil {
		return err
	}
	return os.Rename(file.Name(), path)
}
