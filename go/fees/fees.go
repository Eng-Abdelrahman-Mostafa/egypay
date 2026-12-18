// Package fees computes fee rules: the gateway's cost and the platform's commission per
// transaction, the surcharge a customer pays for choosing a gateway or method, and the net
// settlement, grouped per currency (amounts in different currencies are never added together).
//
//	schedule := fees.NewSchedule().
//		// Paymob cards: 2.75% + 3 EGP.
//		Gateway(fees.PercentBps(275).PlusFixed(3_00).ForProvider("paymob").ForMethod("card")).
//		// Fawry: 1.5%, at least 2.5 EGP, at most 15 EGP.
//		Gateway(fees.PercentBps(150).Min(2_50).Max(15_00).ForProvider("fawry")).
//		// Platform commission: 5% of everything.
//		Commission(fees.PercentBps(500))
//	b := schedule.Quote("paymob", gateway.EGPMoney(1_000_00), "card", false)
//	// b.GatewayCost.Minor == 30_50, b.Commission.Minor == 50_00, b.Net.Minor == 919_50
package fees

import (
	"math"
	"math/big"
	"sort"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Rule is a fee: a percentage in basis points (1/100 of a percent) plus a fixed amount in minor
// units, clamped to a minimum and maximum, applying to the transactions its filters match.
type Rule struct {
	// Bps is the percentage in basis points (275 = 2.75%).
	Bps uint32 `json:"bps"`
	// FixedMinor is the fixed part in minor units of the transaction's currency.
	FixedMinor int64 `json:"fixed_minor"`
	// MinMinor is the minimum fee in minor units.
	MinMinor *int64 `json:"min_minor"`
	// MaxMinor is the maximum fee in minor units.
	MaxMinor *int64 `json:"max_minor"`
	// Provider restricts the rule to this provider (driver config name).
	Provider *string `json:"provider"`
	// Currency restricts the rule to this currency (ISO code).
	Currency *string `json:"currency"`
	// Method restricts the rule to this method kind (card, wallet, kiosk, …).
	Method *string `json:"method"`
	// Name is a name for reports ("card processing", "platform commission").
	Name *string `json:"name"`
}

// PercentBps is a percentage fee in basis points.
func PercentBps(bps uint32) Rule { return Rule{Bps: bps} }

// Fixed is a fixed fee in minor units.
func Fixed(minor int64) Rule { return Rule{FixedMinor: minor} }

// PlusFixed sets the fixed part.
func (r Rule) PlusFixed(minor int64) Rule { r.FixedMinor = minor; return r }

// Min clamps the fee to at least minor.
func (r Rule) Min(minor int64) Rule { r.MinMinor = &minor; return r }

// Max clamps the fee to at most minor.
func (r Rule) Max(minor int64) Rule { r.MaxMinor = &minor; return r }

// ForProvider restricts the rule to provider.
func (r Rule) ForProvider(provider string) Rule { r.Provider = &provider; return r }

// ForCurrency restricts the rule to currency (upper-cased).
func (r Rule) ForCurrency(currency string) Rule {
	upper := []byte(currency)
	for i, c := range upper {
		if c >= 'a' && c <= 'z' {
			upper[i] = c - 'a' + 'A'
		}
	}
	code := string(upper)
	r.Currency = &code
	return r
}

// ForMethod restricts the rule to a method kind.
func (r Rule) ForMethod(method string) Rule { r.Method = &method; return r }

// Named names the rule.
func (r Rule) Named(name string) Rule { r.Name = &name; return r }

// Matches reports whether the rule applies to provider, currency and method ("" = no method).
func (r Rule) Matches(provider string, currency gateway.Currency, method string) bool {
	return (r.Provider == nil || *r.Provider == provider) &&
		(r.Currency == nil || asciiEqualFold(*r.Currency, currency.Code())) &&
		(r.Method == nil || (method != "" && *r.Method == method))
}

func asciiEqualFold(a, b string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := 0; i < len(a); i++ {
		x, y := a[i], b[i]
		if x >= 'A' && x <= 'Z' {
			x += 'a' - 'A'
		}
		if y >= 'A' && y <= 'Z' {
			y += 'a' - 'A'
		}
		if x != y {
			return false
		}
	}
	return true
}

// specificity is how specific the rule is (more filters win).
func (r Rule) specificity() int {
	n := 0
	for _, set := range []bool{r.Provider != nil, r.Currency != nil, r.Method != nil} {
		if set {
			n++
		}
	}
	return n
}

// raw is percent (rounded half up) + fixed, clamped to min and max, on max(amount, 0).
func (r Rule) raw(amount gateway.Money) (fee, gross *big.Int) {
	gross = big.NewInt(max(amount.Minor, 0))
	fee = new(big.Int).Mul(gross, new(big.Int).SetUint64(uint64(r.Bps)))
	fee.Add(fee, big.NewInt(5_000))
	fee.Quo(fee, big.NewInt(10_000))
	fee.Add(fee, big.NewInt(r.FixedMinor))
	if r.MinMinor != nil && fee.Cmp(big.NewInt(*r.MinMinor)) < 0 {
		fee.SetInt64(*r.MinMinor)
	}
	if r.MaxMinor != nil && fee.Cmp(big.NewInt(*r.MaxMinor)) > 0 {
		fee.SetInt64(*r.MaxMinor)
	}
	return fee, gross
}

func saturate(v *big.Int) int64 {
	if !v.IsInt64() {
		return math.MaxInt64
	}
	return v.Int64()
}

// Fee is the fee on amount, rounded half up to the minor unit, never more than the amount.
func (r Rule) Fee(amount gateway.Money) gateway.Money {
	fee, gross := r.raw(amount)
	if fee.Sign() < 0 {
		fee.SetInt64(0)
	}
	if fee.Cmp(gross) > 0 {
		fee.Set(gross)
	}
	return gateway.NewMoney(saturate(fee), amount.Currency)
}

// Breakdown is the fees on one transaction.
type Breakdown struct {
	// Gross is what the customer paid.
	Gross gateway.Money `json:"gross"`
	// GatewayCost is what the gateway keeps.
	GatewayCost gateway.Money `json:"gateway_cost"`
	// Commission is the platform's commission.
	Commission gateway.Money `json:"commission"`
	// Net is what is left: gross − gateway cost − commission (never below zero).
	Net gateway.Money `json:"net"`
	// Rules are the names of the rules that applied (gateway cost first).
	Rules []string `json:"rules"`
}

// Schedule holds gateway-cost, commission and surcharge rules. For each, the most specific
// matching rule applies (ties: the first added).
type Schedule struct {
	// GatewayRules are the gateway cost rules.
	GatewayRules []Rule `json:"gateway"`
	// CommissionRules are the commission rules.
	CommissionRules []Rule `json:"commission"`
	// SurchargeRules are the customer surcharge rules: added to what the customer pays for a
	// gateway or method.
	SurchargeRules []Rule `json:"surcharge"`
}

// NewSchedule is an empty schedule (no fees).
func NewSchedule() *Schedule {
	return &Schedule{GatewayRules: []Rule{}, CommissionRules: []Rule{}, SurchargeRules: []Rule{}}
}

// Gateway adds a gateway-cost rule.
func (s *Schedule) Gateway(rule Rule) *Schedule {
	s.GatewayRules = append(s.GatewayRules, rule)
	return s
}

// Commission adds a commission rule.
func (s *Schedule) Commission(rule Rule) *Schedule {
	s.CommissionRules = append(s.CommissionRules, rule)
	return s
}

// Surcharge adds a customer surcharge rule.
func (s *Schedule) Surcharge(rule Rule) *Schedule {
	s.SurchargeRules = append(s.SurchargeRules, rule)
	return s
}

func best(rules []Rule, provider string, currency gateway.Currency, method string) *Rule {
	var out *Rule
	for i := range rules {
		rule := &rules[i]
		if !rule.Matches(provider, currency, method) {
			continue
		}
		if out == nil || rule.specificity() > out.specificity() {
			out = rule
		}
	}
	return out
}

// SurchargeFor is the surcharge for paying amount through provider with method ("" = none);
// zero when no rule matches. A surcharge isn't capped by the amount: it is added to it.
func (s *Schedule) SurchargeFor(provider string, amount gateway.Money, method string) gateway.Money {
	rule := best(s.SurchargeRules, provider, amount.Currency, method)
	if rule == nil {
		return gateway.NewMoney(0, amount.Currency)
	}
	fee, _ := rule.raw(amount)
	if fee.Sign() < 0 {
		fee.SetInt64(0)
	}
	return gateway.NewMoney(saturate(fee), amount.Currency)
}

// Quote is the fees on amount paid through provider with method ("" = none). A transaction paid
// from the customer's balance (no gateway involved) is free of both.
func (s *Schedule) Quote(provider string, amount gateway.Money, method string, paidFromBalance bool) Breakdown {
	zero := gateway.NewMoney(0, amount.Currency)
	rules := []string{}
	gatewayCost, commission := zero, zero
	if !paidFromBalance {
		gatewayRule := best(s.GatewayRules, provider, amount.Currency, method)
		commissionRule := best(s.CommissionRules, provider, amount.Currency, method)
		for _, rule := range []*Rule{gatewayRule, commissionRule} {
			if rule != nil && rule.Name != nil {
				rules = append(rules, *rule.Name)
			}
		}
		if gatewayRule != nil {
			gatewayCost = gatewayRule.Fee(amount)
		}
		if commissionRule != nil {
			commission = commissionRule.Fee(amount)
		}
	}
	net := max(amount.Minor-gatewayCost.Minor-commission.Minor, 0)
	return Breakdown{
		Gross:       amount,
		GatewayCost: gatewayCost,
		Commission:  commission,
		Net:         gateway.NewMoney(net, amount.Currency),
		Rules:       rules,
	}
}

// Totals are the totals for one currency.
type Totals struct {
	// Count is the number of transactions counted.
	Count uint64 `json:"count"`
	// Gross is the total gross.
	Gross gateway.Money `json:"gross"`
	// GatewayCost is the total gateway cost.
	GatewayCost gateway.Money `json:"gateway_cost"`
	// Commission is the total commission.
	Commission gateway.Money `json:"commission"`
	// Net is the total net settlement.
	Net gateway.Money `json:"net"`
}

// Summarize totals breakdowns per currency code.
func (s *Schedule) Summarize(breakdowns []Breakdown) map[string]*Totals {
	totals := map[string]*Totals{}
	for _, b := range breakdowns {
		code := b.Gross.Currency.Code()
		entry, ok := totals[code]
		if !ok {
			zero := gateway.NewMoney(0, b.Gross.Currency)
			entry = &Totals{Gross: zero, GatewayCost: zero, Commission: zero, Net: zero}
			totals[code] = entry
		}
		entry.Count++
		entry.Gross.Minor += b.Gross.Minor
		entry.GatewayCost.Minor += b.GatewayCost.Minor
		entry.Commission.Minor += b.Commission.Minor
		entry.Net.Minor += b.Net.Minor
	}
	return totals
}

// Currencies lists the currency codes of a summary, sorted.
func Currencies(totals map[string]*Totals) []string {
	out := make([]string, 0, len(totals))
	for code := range totals {
		out = append(out, code)
	}
	sort.Strings(out)
	return out
}
