// Command reconciler recomputes the ledger's monthly figures and invariants and compares them with what is stored
// (docs/runbooks/reconciliation.md).
//
// Exit status: 0 every check passed, 1 differences were found, 2 the checks could not be carried out.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"regexp"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/checks"
	"github.com/Viraj281105/Finguard-AI/reconciler/internal/report"
)

// dsnVariable holds the connection string. It is not a flag, so the password never shows in a process list.
const dsnVariable = "FINGUARD_RECONCILER_DSN"

const (
	exitPass        = 0
	exitDifferences = 1
	exitError       = 2
)

func main() {
	os.Exit(run(context.Background(), os.Args[1:], os.Getenv, os.Stderr))
}

type config struct {
	options checks.Options
	report  string
	metrics string
	timeout time.Duration
}

var monthForm = regexp.MustCompile(`^[0-9]{4}-(0[1-9]|1[0-2])$`)

func parse(args []string, output io.Writer) (config, error) {
	var c config
	flags := flag.NewFlagSet("reconciler", flag.ContinueOnError)
	flags.SetOutput(output)
	flags.StringVar(&c.options.User, "user", "", "compare only this user id")
	flags.StringVar(&c.options.Month, "month", "", "compare only this month, YYYY-MM")
	flags.DurationVar(&c.options.OutboxMaxAge, "outbox-max-age", 15*time.Minute,
		"how long an event may wait before it counts as stuck; younger ones defer their month")
	flags.StringVar(&c.report, "report", "report.json", "where to write the report")
	flags.StringVar(&c.metrics, "metrics", "", "where to write Prometheus textfile metrics (optional)")
	flags.DurationVar(&c.timeout, "timeout", 10*time.Minute, "give up after this long")
	if err := flags.Parse(args); err != nil {
		return c, err
	}
	var problem string
	switch {
	case flags.NArg() > 0:
		problem = "unexpected argument " + flags.Arg(0)
	case c.options.Month != "" && !monthForm.MatchString(c.options.Month):
		problem = "-month must look like 2026-01"
	case c.options.OutboxMaxAge <= 0 || c.timeout <= 0:
		problem = "durations must be positive"
	case c.report == "":
		problem = "-report must name a file"
	default:
		return c, nil
	}
	fmt.Fprintln(output, problem)
	return c, errors.New(problem)
}

func run(ctx context.Context, args []string, getenv func(string) string, output io.Writer) int {
	c, err := parse(args, output)
	if err != nil {
		return exitError // including -h: exit 0 is reserved for a ledger that was checked and is clean
	}
	started := time.Now()
	// An earlier report must not be mistaken for this run's.
	if err := os.Remove(c.report); err != nil && !errors.Is(err, os.ErrNotExist) {
		fmt.Fprintln(output, "cannot remove the previous report:", err)
		return exitError
	}

	result, err := reconcile(ctx, c, getenv(dsnVariable))
	if err != nil {
		result = report.Failed(err.Error(), c.options, started)
	}
	summarise(output, result)

	if err := result.Write(c.report); err != nil {
		fmt.Fprintln(output, "cannot write the report:", err)
		return exitError
	}
	if c.metrics != "" {
		if err := result.WriteMetrics(c.metrics, time.Now()); err != nil {
			fmt.Fprintln(output, "cannot write the metrics:", err)
			return exitError
		}
	}
	switch result.Status {
	case report.Pass:
		return exitPass
	case report.Fail:
		return exitDifferences
	default:
		return exitError
	}
}

func reconcile(ctx context.Context, c config, dsn string) (report.Report, error) {
	started := time.Now()
	var none report.Report
	if strings.TrimSpace(dsn) == "" {
		return none, errors.New(dsnVariable + " is not set")
	}
	settings, err := pgx.ParseConfig(dsn)
	if err != nil {
		return none, errors.New(dsnVariable + " is not a valid connection string") // the parser's text could quote it
	}
	ctx, cancel := context.WithTimeout(ctx, c.timeout)
	defer cancel()
	conn, err := pgx.ConnectConfig(ctx, settings)
	if err != nil {
		return none, fmt.Errorf("cannot connect: %w", err)
	}
	defer func() { _ = conn.Close(context.WithoutCancel(ctx)) }()
	outcome, err := checks.Run(ctx, conn, c.options)
	if err != nil {
		return none, err
	}
	result := report.New(outcome, c.options, started)
	// A mistyped selection must not read as a clean ledger; anything that was found is still reported.
	selected := c.options.User != "" || c.options.Month != ""
	if selected && result.Status == report.Pass && outcome.MonthsCompared+outcome.MonthsDeferred == 0 {
		return none, errors.New("no user-month matches the selection")
	}
	return result, nil
}

func summarise(output io.Writer, r report.Report) {
	if r.Status == report.Error {
		fmt.Fprintln(output, "reconciliation could not run:", r.Error)
		return
	}
	for _, check := range r.Checks {
		fmt.Fprintf(output, "%-24s %s  violations=%d delta=%s\n", check.Check, check.Status, check.Violations, check.Delta)
		for _, s := range check.Samples {
			fmt.Fprintf(output, "  %s: expected %s, found %s\n",
				strings.TrimSpace(s.User+" "+s.Month+" "+s.Field), s.Expected, s.Actual)
		}
	}
	fmt.Fprintf(output, "%s: %d user-months compared, %d deferred\n", r.Status, r.MonthsCompared, r.MonthsDeferred)
}
