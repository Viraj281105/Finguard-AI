// Package ledger recomputes a user-month's figures from ledger rows.
//
// It is an independent implementation of the definitions the backend uses (04 §6): it shares no code with it, only the
// category taxonomy contract and the hand-computed golden dataset. Money is held as whole hundredths (paise) in
// math/big, so no value is ever rounded on the way in or overflows on the way up.
package ledger

import (
	"errors"
	"math/big"
	"regexp"
	"strings"
)

// Flow says how a category counts. Direction types are the transaction types the category may be put on.
const (
	flowIncome      = "INCOME"
	flowExpense     = "EXPENSE"
	flowNonSpending = "NON_SPENDING"
	flowRefund      = "REFUND"
	flowUnknown     = "UNKNOWN"
)

// Category is one entry of the taxonomy.
type Category struct {
	Flow  string
	Types []string
}

func category(flow string, types ...string) Category { return Category{Flow: flow, Types: types} }

// Categories mirrors contracts/categories.json; a test keeps the two equal.
var Categories = map[string]Category{
	"INCOME":        category(flowIncome, "INCOME"),
	"GROCERIES":     category(flowExpense, "EXPENSE"),
	"DINING":        category(flowExpense, "EXPENSE"),
	"TRANSPORT":     category(flowExpense, "EXPENSE"),
	"HOUSING":       category(flowExpense, "EXPENSE"),
	"UTILITIES":     category(flowExpense, "EXPENSE"),
	"HEALTHCARE":    category(flowExpense, "EXPENSE"),
	"INSURANCE":     category(flowExpense, "EXPENSE"),
	"SHOPPING":      category(flowExpense, "EXPENSE"),
	"SUBSCRIPTIONS": category(flowExpense, "EXPENSE"),
	"EDUCATION":     category(flowExpense, "EXPENSE"),
	"ENTERTAINMENT": category(flowExpense, "EXPENSE"),
	"FEES":          category(flowExpense, "EXPENSE"),
	"LOAN_PAYMENTS": category(flowExpense, "EXPENSE"),
	"INVESTMENTS":   category(flowNonSpending, "INCOME", "EXPENSE"),
	"TRANSFERS":     category(flowNonSpending, "INCOME", "EXPENSE"),
	"CARD_PAYMENTS": category(flowNonSpending, "EXPENSE"),
	"REFUNDS":       category(flowRefund, "INCOME"),
	"UNCATEGORIZED": category(flowUnknown, "INCOME", "EXPENSE"),
}

// Entry is what the figures depend on. An empty Category means none was assigned.
type Entry struct {
	Type        string
	Amount      *big.Int
	Category    string
	NeedsReview bool
}

// Figures are one month's totals in hundredths. SavingsRate is a percentage in hundredths, nil without income.
type Figures struct {
	Income, GrossExpenses, Refunds, Expenses, NetCashFlow, SavingsRate *big.Int
	Count                                                              int
}

// Equal compares every figure exactly.
func (f Figures) Equal(o Figures) bool {
	same := func(a, b *big.Int) bool {
		if a == nil || b == nil {
			return a == b
		}
		return a.Cmp(b) == 0
	}
	return f.Count == o.Count && same(f.Income, o.Income) && same(f.GrossExpenses, o.GrossExpenses) &&
		same(f.Refunds, o.Refunds) && same(f.Expenses, o.Expenses) && same(f.NetCashFlow, o.NetCashFlow) &&
		same(f.SavingsRate, o.SavingsRate)
}

// Compute totals the rows of one month.
func Compute(entries []Entry) Figures {
	income, gross, refunds := new(big.Int), new(big.Int), new(big.Int)
	for _, e := range entries {
		flow := flowUnknown
		if c, ok := Categories[e.Category]; ok {
			flow = c.Flow
		}
		// An unconfirmed automatic category must never make money disappear from the totals.
		if e.NeedsReview && (flow == flowNonSpending || flow == flowRefund) {
			flow = flowUnknown
		}
		if flow == flowNonSpending {
			continue
		}
		switch e.Type {
		case "INCOME":
			if flow == flowRefund || flow == flowExpense {
				refunds.Add(refunds, e.Amount)
			} else {
				income.Add(income, e.Amount)
			}
		case "EXPENSE":
			if flow == flowExpense || flow == flowUnknown {
				gross.Add(gross, e.Amount)
			}
		}
	}
	expenses := new(big.Int).Sub(gross, refunds)
	if expenses.Sign() < 0 {
		expenses.SetInt64(0)
	}
	net := new(big.Int).Sub(new(big.Int).Add(income, refunds), gross)
	f := Figures{Income: income, GrossExpenses: gross, Refunds: refunds, Expenses: expenses, NetCashFlow: net,
		Count: len(entries)}
	if income.Sign() > 0 {
		f.SavingsRate = divideHalfUp(new(big.Int).Mul(net, big.NewInt(10_000)), income)
	}
	return f
}

// divideHalfUp divides by a positive divisor, rounding halves away from zero.
func divideHalfUp(dividend, divisor *big.Int) *big.Int {
	quotient, remainder := new(big.Int).QuoRem(dividend, divisor, new(big.Int))
	if new(big.Int).Lsh(new(big.Int).Abs(remainder), 1).Cmp(divisor) >= 0 {
		quotient.Add(quotient, big.NewInt(int64(dividend.Sign())))
	}
	return quotient
}

var decimalText = regexp.MustCompile(`^(-?)([0-9]+)(?:\.([0-9]+))?$`)

// ParseHundredths reads a plain decimal string with at most two significant decimals.
func ParseHundredths(text string) (*big.Int, error) {
	parts := decimalText.FindStringSubmatch(text)
	if parts == nil {
		return nil, errors.New("not a plain decimal number")
	}
	fraction := strings.TrimRight(parts[3], "0")
	if len(fraction) > 2 {
		return nil, errors.New("more than two decimal places")
	}
	value, ok := new(big.Int).SetString(parts[1]+parts[2]+fraction+strings.Repeat("0", 2-len(fraction)), 10)
	if !ok {
		return nil, errors.New("not a plain decimal number")
	}
	return value, nil
}

// FormatHundredths writes a value as a decimal string with two decimals.
func FormatHundredths(value *big.Int) string {
	whole, cents := new(big.Int).QuoRem(new(big.Int).Abs(value), big.NewInt(100), new(big.Int))
	sign := ""
	if value.Sign() < 0 {
		sign = "-"
	}
	digits := cents.String()
	return sign + whole.String() + "." + strings.Repeat("0", 2-len(digits)) + digits
}
