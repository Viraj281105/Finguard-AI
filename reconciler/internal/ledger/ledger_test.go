package ledger_test

import (
	"encoding/json"
	"math/big"
	"os"
	"slices"
	"testing"

	"pgregory.net/rapid"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/golden"
	"github.com/Viraj281105/Finguard-AI/reconciler/internal/ledger"
)

const repo = "../../../"

func TestGoldenMonths(t *testing.T) {
	data, err := golden.Load(repo + "contracts/golden/ledger-golden.json")
	if err != nil {
		t.Fatal(err)
	}
	checked := 0
	for _, user := range data.Users {
		byMonth := map[string][]ledger.Entry{}
		for _, tx := range user.Transactions {
			byMonth[tx.Date[:7]] = append(byMonth[tx.Date[:7]], tx.Entry(t))
		}
		if len(byMonth) != len(user.Months) {
			t.Fatalf("%s: %d months of transactions, %d expected months", user.ID, len(byMonth), len(user.Months))
		}
		for _, want := range user.Months {
			got := ledger.Compute(byMonth[want.Month])
			rate := (*string)(nil)
			if got.SavingsRate != nil {
				text := ledger.FormatHundredths(got.SavingsRate)
				rate = &text
			}
			for _, field := range []struct{ name, got, want string }{
				{"income", ledger.FormatHundredths(got.Income), want.Income},
				{"grossExpenses", ledger.FormatHundredths(got.GrossExpenses), want.GrossExpenses},
				{"refunds", ledger.FormatHundredths(got.Refunds), want.Refunds},
				{"expenses", ledger.FormatHundredths(got.Expenses), want.Expenses},
				{"netCashFlow", ledger.FormatHundredths(got.NetCashFlow), want.NetCashFlow},
				{"savingsRate", orNull(rate), orNull(want.SavingsRate)},
			} {
				if field.got != field.want {
					t.Errorf("%s %s %s = %s, want %s", user.ID, want.Month, field.name, field.got, field.want)
				}
			}
			if got.Count != want.TransactionCount {
				t.Errorf("%s %s count = %d, want %d", user.ID, want.Month, got.Count, want.TransactionCount)
			}
			checked++
		}
	}
	if checked < 12 {
		t.Fatalf("only %d months checked", checked)
	}
}

func orNull(s *string) string {
	if s == nil {
		return "null"
	}
	return *s
}

// The taxonomy is written out again here on purpose; this keeps the copy honest against the shared contract.
func TestTaxonomyMatchesTheContract(t *testing.T) {
	raw, err := os.ReadFile(repo + "contracts/categories.json")
	if err != nil {
		t.Fatal(err)
	}
	var contract struct {
		Categories []struct {
			ID    string   `json:"id"`
			Flow  string   `json:"flow"`
			Types []string `json:"types"`
		} `json:"categories"`
	}
	if err := json.Unmarshal(raw, &contract); err != nil {
		t.Fatal(err)
	}
	if len(contract.Categories) != len(ledger.Categories) {
		t.Fatalf("contract has %d categories, reconciler %d", len(contract.Categories), len(ledger.Categories))
	}
	for _, c := range contract.Categories {
		got, ok := ledger.Categories[c.ID]
		if !ok || got.Flow != c.Flow || !slices.Equal(got.Types, c.Types) {
			t.Errorf("category %s: reconciler %+v, contract flow %s types %v", c.ID, got, c.Flow, c.Types)
		}
	}
}

func TestParseHundredths(t *testing.T) {
	for text, want := range map[string]string{
		"0": "0", "1": "100", "1.5": "150", "1.05": "105", "-0.01": "-1", "10000000000000.30": "1000000000000030",
		"2.500": "250",
	} {
		got, err := ledger.ParseHundredths(text)
		if err != nil || got.String() != want {
			t.Errorf("ParseHundredths(%q) = %v, %v; want %s", text, got, err, want)
		}
	}
	for _, text := range []string{"", "-", ".", "1.", ".5", "1.005", "1e3", "NaN", "+1", " 1", "1 ", "1,00", "--1", "0x10", "١"} {
		if got, err := ledger.ParseHundredths(text); err == nil {
			t.Errorf("ParseHundredths(%q) accepted as %s", text, got)
		}
	}
}

func FuzzParseHundredths(f *testing.F) {
	for _, seed := range []string{"0.00", "-1.00", "10000000000000.00", "1.005", "abc", "", "-.5"} {
		f.Add(seed)
	}
	f.Fuzz(func(t *testing.T, text string) {
		value, err := ledger.ParseHundredths(text)
		if err != nil {
			return
		}
		again, err := ledger.ParseHundredths(ledger.FormatHundredths(value))
		if err != nil || again.Cmp(value) != 0 {
			t.Fatalf("%q parsed to %s but did not survive formatting: %v %v", text, value, again, err)
		}
	})
}

func entries(t *rapid.T) []ledger.Entry {
	names := []string{""}
	for name := range ledger.Categories {
		names = append(names, name)
	}
	slices.Sort(names) // map order would make failures unrepeatable
	return rapid.SliceOfN(rapid.Custom(func(t *rapid.T) ledger.Entry {
		return ledger.Entry{
			Type:        rapid.SampledFrom([]string{"INCOME", "EXPENSE"}).Draw(t, "type"),
			Amount:      big.NewInt(rapid.Int64Range(1, 1_000_000_000_000_000).Draw(t, "paise")),
			Category:    rapid.SampledFrom(names).Draw(t, "category"),
			NeedsReview: rapid.Bool().Draw(t, "needsReview"),
		}
	}), 1, 40).Draw(t, "entries")
}

func TestNetCashFlowIdentity(t *testing.T) {
	rapid.Check(t, func(t *rapid.T) {
		f := ledger.Compute(entries(t))
		want := new(big.Int).Sub(new(big.Int).Add(f.Income, f.Refunds), f.GrossExpenses)
		if f.NetCashFlow.Cmp(want) != 0 {
			t.Fatalf("net %s, income+refunds-gross %s", f.NetCashFlow, want)
		}
		offset := new(big.Int).Sub(f.GrossExpenses, f.Refunds)
		if offset.Sign() < 0 {
			offset.SetInt64(0)
		}
		if f.Expenses.Cmp(offset) != 0 {
			t.Fatalf("expenses %s, want %s", f.Expenses, offset)
		}
		if (f.SavingsRate == nil) != (f.Income.Sign() == 0) {
			t.Fatalf("savings rate %v with income %s", f.SavingsRate, f.Income)
		}
	})
}

func TestRowOrderNeverMatters(t *testing.T) {
	rapid.Check(t, func(t *rapid.T) {
		original := entries(t)
		shuffled := rapid.Permutation(original).Draw(t, "shuffled")
		if a, b := ledger.Compute(original), ledger.Compute(shuffled); !a.Equal(b) {
			t.Fatalf("%+v != %+v", a, b)
		}
	})
}
