package report_test

import (
	"encoding/json"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/checks"
	"github.com/Viraj281105/Finguard-AI/reconciler/internal/report"
)

const schemaPath = "../../../contracts/reconciliation/report.v1.json"

var at = time.Date(2026, 12, 1, 2, 30, 0, 0, time.UTC)

func passing() checks.Outcome {
	return checks.Outcome{MonthsCompared: 11, MonthsDeferred: 1, Checks: []checks.Result{
		{Name: checks.MonthlySummary, Delta: new(big.Int)},
		{Name: checks.OutboxLag, Delta: new(big.Int)},
	}}
}

func failing() checks.Outcome {
	o := passing()
	o.Checks[0] = checks.Result{Name: checks.MonthlySummary, Violations: 1, Delta: big.NewInt(1), Samples: []checks.Sample{
		{User: "u-1", Month: "2026-02", Field: "income", Expected: "40000.00", Actual: "40000.01", Delta: "0.01"}}}
	return o
}

func TestStatusAndDecimalDelta(t *testing.T) {
	r := report.New(failing(), checks.Options{User: "u-1"}, at)
	if r.Status != "fail" || r.Checks[0].Status != "fail" || r.Checks[0].Delta != "0.01" || r.Checks[1].Status != "pass" ||
		r.Checks[1].Delta != "0.00" || r.StartedAt != "2026-12-01T02:30:00Z" || r.Selector.User != "u-1" {
		t.Fatalf("%+v", r)
	}
	if p := report.New(passing(), checks.Options{}, at); p.Status != "pass" || p.MonthsDeferred != 1 {
		t.Fatalf("%+v", p)
	}
}

func TestEveryKindOfReportConformsToTheSchema(t *testing.T) {
	var schema map[string]any
	raw, err := os.ReadFile(schemaPath)
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(raw, &schema); err != nil {
		t.Fatal(err)
	}
	for name, r := range map[string]report.Report{
		"pass":  report.New(passing(), checks.Options{}, at),
		"fail":  report.New(failing(), checks.Options{Month: "2026-02"}, at),
		"error": report.Failed("cannot connect", checks.Options{}, at),
	} {
		path := filepath.Join(t.TempDir(), "report.json")
		if err := r.Write(path); err != nil {
			t.Fatal(err)
		}
		written, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		var document any
		if err := json.Unmarshal(written, &document); err != nil {
			t.Fatal(err)
		}
		for _, problem := range conform("$", document, schema) {
			t.Errorf("%s report: %s", name, problem)
		}
	}
}

// The validator must be able to say no, or the test above proves nothing.
func TestTheSchemaRejectsAForeignDocument(t *testing.T) {
	var schema map[string]any
	raw, err := os.ReadFile(schemaPath)
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(raw, &schema); err != nil {
		t.Fatal(err)
	}
	for _, document := range []string{
		`{}`,
		`{"schemaVersion":1,"startedAt":"x","status":"maybe","selector":{},"monthsCompared":0,"monthsDeferred":0,"checks":[]}`,
		`{"schemaVersion":1,"startedAt":"2026-12-01T02:30:00Z","status":"pass","selector":{},"monthsCompared":0,
		  "monthsDeferred":0,"checks":[{"check":"outbox_lag","status":"pass","violations":0,"delta":0.1,"samples":[]}]}`,
		`{"schemaVersion":1,"startedAt":"2026-12-01T02:30:00Z","status":"pass","selector":{},"monthsCompared":0,
		  "monthsDeferred":0,"checks":[],"title":"leaked narration"}`,
	} {
		var parsed any
		if err := json.Unmarshal([]byte(document), &parsed); err != nil {
			t.Fatal(err)
		}
		if len(conform("$", parsed, schema)) == 0 {
			t.Errorf("accepted %s", document)
		}
	}
}

// conform checks the subset of JSON Schema that the report schema uses.
func conform(path string, value any, schema map[string]any) []string {
	problems := []string{}
	fail := func(format string, args ...any) { problems = append(problems, path+": "+fmt.Sprintf(format, args...)) }
	if want, ok := schema["const"]; ok && value != want {
		fail("is %v, want %v", value, want)
	}
	if allowed, ok := schema["enum"].([]any); ok && !slices.Contains(allowed, value) {
		fail("%v is not one of %v", value, allowed)
	}
	switch schema["type"] {
	case "object":
		object, ok := value.(map[string]any)
		if !ok {
			fail("not an object")
			return problems
		}
		properties, _ := schema["properties"].(map[string]any)
		required, _ := schema["required"].([]any)
		for _, name := range required {
			if _, ok := object[name.(string)]; !ok {
				fail("missing %s", name)
			}
		}
		for name, child := range object {
			if property, ok := properties[name].(map[string]any); ok {
				problems = append(problems, conform(path+"."+name, child, property)...)
			} else if schema["additionalProperties"] == false {
				fail("unexpected %s", name)
			}
		}
	case "array":
		list, ok := value.([]any)
		if !ok {
			fail("not an array")
			return problems
		}
		if max, ok := schema["maxItems"].(float64); ok && len(list) > int(max) {
			fail("too many items")
		}
		items, _ := schema["items"].(map[string]any)
		for i, child := range list {
			problems = append(problems, conform(fmt.Sprintf("%s[%d]", path, i), child, items)...)
		}
	case "string":
		text, ok := value.(string)
		if !ok {
			fail("not a string")
		} else if pattern, ok := schema["pattern"].(string); ok && !regexp.MustCompile(pattern).MatchString(text) {
			fail("%q does not match %s", text, pattern)
		}
	case "integer":
		number, ok := value.(float64)
		if !ok || number != float64(int64(number)) {
			fail("not an integer")
		} else if min, ok := schema["minimum"].(float64); ok && number < min {
			fail("below %v", min)
		}
	}
	return problems
}

func metrics(t *testing.T, path string) map[string]string {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	values := map[string]string{}
	for _, line := range strings.Split(strings.TrimSpace(string(raw)), "\n") {
		if !strings.HasPrefix(line, "#") {
			name, value, _ := strings.Cut(line, " ")
			values[name] = value
		}
	}
	return values
}

func TestMetricsRememberTheLastSuccessfulFullRun(t *testing.T) {
	path := filepath.Join(t.TempDir(), "reconcile.prom")
	write := func(r report.Report, when time.Time) map[string]string {
		if err := r.WriteMetrics(path, when); err != nil {
			t.Fatal(err)
		}
		return metrics(t, path)
	}
	first := write(report.New(passing(), checks.Options{}, at), at)
	success := fmt.Sprint(at.Unix())
	for name, want := range map[string]string{
		"finguard_reconcile_ok": "1", "finguard_reconcile_last_success_timestamp": success,
		"finguard_reconcile_last_run_timestamp": success, "finguard_reconcile_months_compared": "11",
		"finguard_reconcile_months_deferred":                      "1",
		`finguard_reconcile_delta_total{check="monthly_summary"}`: "0.00",
		`finguard_reconcile_violations{check="outbox_lag"}`:       "0",
	} {
		if first[name] != want {
			t.Errorf("%s = %q, want %q", name, first[name], want)
		}
	}

	later := at.Add(24 * time.Hour)
	bad := write(report.New(failing(), checks.Options{}, later), later)
	if bad["finguard_reconcile_ok"] != "0" || bad["finguard_reconcile_last_success_timestamp"] != success ||
		bad[`finguard_reconcile_delta_total{check="monthly_summary"}`] != "0.01" ||
		bad[`finguard_reconcile_violations{check="monthly_summary"}`] != "1" ||
		bad["finguard_reconcile_last_run_timestamp"] != fmt.Sprint(later.Unix()) {
		t.Errorf("after a failure: %v", bad)
	}
	broken := write(report.Failed("cannot connect", checks.Options{}, later), later)
	if broken["finguard_reconcile_ok"] != "0" || broken["finguard_reconcile_last_success_timestamp"] != success {
		t.Errorf("after a run that could not happen: %v", broken)
	}
	// A run over one user says nothing about the whole ledger.
	partial := write(report.New(passing(), checks.Options{User: "u-1"}, later), later)
	if partial["finguard_reconcile_last_success_timestamp"] != success {
		t.Errorf("a partial run moved the last success: %v", partial)
	}
}

func TestNoSuccessIsInventedBeforeTheFirstOne(t *testing.T) {
	path := filepath.Join(t.TempDir(), "reconcile.prom")
	if err := report.New(failing(), checks.Options{}, at).WriteMetrics(path, at); err != nil {
		t.Fatal(err)
	}
	if got, ok := metrics(t, path)["finguard_reconcile_last_success_timestamp"]; ok {
		t.Fatal("last success", got)
	}
}
