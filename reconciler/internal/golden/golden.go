// Package golden reads contracts/golden/ledger-golden.json, the hand-computed dataset shared with the backend's tests.
package golden

import (
	"encoding/json"
	"os"
	"testing"

	"github.com/Viraj281105/Finguard-AI/reconciler/internal/ledger"
)

// Data is the whole file.
type Data struct {
	Users []struct {
		ID string `json:"id"`
		// Invalid marks rows the application would refuse; they test the definitions but are not seeded as a clean ledger.
		Invalid      bool          `json:"invalidForTheLedger"`
		Transactions []Transaction `json:"transactions"`
		Months       []Month       `json:"months"`
	} `json:"users"`
}

// Transaction is one synthetic ledger row.
type Transaction struct {
	Date        string  `json:"date"`
	Type        string  `json:"type"`
	Amount      string  `json:"amount"`
	Category    *string `json:"category"`
	NeedsReview bool    `json:"needsReview"`
}

// Month holds the expected figures of one user-month.
type Month struct {
	Month            string  `json:"month"`
	Income           string  `json:"income"`
	GrossExpenses    string  `json:"grossExpenses"`
	Refunds          string  `json:"refunds"`
	Expenses         string  `json:"expenses"`
	NetCashFlow      string  `json:"netCashFlow"`
	SavingsRate      *string `json:"savingsRate"`
	TransactionCount int     `json:"transactionCount"`
}

// Load reads the dataset.
func Load(path string) (Data, error) {
	var data Data
	raw, err := os.ReadFile(path)
	if err != nil {
		return data, err
	}
	return data, json.Unmarshal(raw, &data)
}

// Entry converts a row for the figure calculation, failing the test on a malformed amount.
func (x Transaction) Entry(t testing.TB) ledger.Entry {
	t.Helper()
	amount, err := ledger.ParseHundredths(x.Amount)
	if err != nil {
		t.Fatal(err)
	}
	entry := ledger.Entry{Type: x.Type, Amount: amount, NeedsReview: x.NeedsReview}
	if x.Category != nil {
		entry.Category = *x.Category
	}
	return entry
}
