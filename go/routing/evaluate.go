package routing

import (
	_ "embed"
	"encoding/json"
	"fmt"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	_ "time/tzdata" // a zone database even on hosts without one (the host's is preferred)

	"github.com/eng-abdelrahman-mostafa/egypay/go/fx"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// The pure evaluation: rules + context + clock → a Plan (what is snapshotted on an intent), and
// plan + gateway facts → a Decision (re-run whenever the snapshot is used).
//
// Nothing here does I/O or reads a clock or a global: the same inputs give the same decision in
// every language port (the conformance vectors under spec/vectors/egypay/routing pin it).

// GatewayFact is what evaluation knows about one gateway of the owner.
type GatewayFact struct {
	// Driver is the driver behind the config name.
	Driver string `json:"driver"`
	// Configured: the owner has every required credential.
	Configured bool `json:"configured"`
	// Enabled is option enabled (default true).
	Enabled bool `json:"enabled"`
	// CircuitOpen: the circuit breaker is open.
	CircuitOpen bool `json:"circuit_open"`
	// Methods are the method kinds it offers (the driver's, narrowed by option methods); empty =
	// unknown.
	Methods []string `json:"methods"`
	// Currencies are the presentment currencies it takes (the fact sheet narrowed by option
	// currencies); nil = any.
	Currencies []string `json:"currencies"`
	// MethodCurrencies are methods available only in some currencies.
	MethodCurrencies map[string][]string `json:"method_currencies"`
	// Limits are per-currency limits ({"USD": {"min_minor": "50"}}).
	Limits map[string]Limit `json:"limits"`
	// Granularity is the per-currency step ({"KWD": "10"}).
	Granularity map[string]string `json:"granularity"`
	// DefaultCurrency is the currency it settles in by default, when it has one.
	DefaultCurrency *string `json:"default_currency,omitempty"`
	// Label is the display name.
	Label *string `json:"label,omitempty"`
}

// UnmarshalJSON reads a fact (enabled defaults to true, the rest to empty).
func (f *GatewayFact) UnmarshalJSON(data []byte) error {
	type plain GatewayFact
	out := plain{Enabled: true}
	if err := gateway.UnmarshalJSON(data, &out); err != nil {
		return err
	}
	*f = GatewayFact(out)
	return nil
}

// Takes reports whether it takes currency.
func (f GatewayFact) Takes(currency string) bool {
	if f.Currencies == nil {
		return true
	}
	for _, c := range f.Currencies {
		if asciiEqualFold(c, currency) {
			return true
		}
	}
	return false
}

// Step is the step amounts in currency must be a multiple of.
func (f GatewayFact) Step(currency string) int64 {
	if text, ok := f.Granularity[currency]; ok {
		if step, err := strconv.ParseInt(text, 10, 64); err == nil && step > 0 {
			return step
		}
	}
	return 1
}

// Limit is a minimum and/or maximum in one currency (minor units as decimal strings).
type Limit struct {
	// MinMinor is the smallest amount.
	MinMinor *string `json:"min_minor,omitempty"`
	// MaxMinor is the largest amount.
	MaxMinor *string `json:"max_minor,omitempty"`
}

// NewLimit is a limit (nil: no bound).
func NewLimit(min, max *int64) Limit {
	l := Limit{}
	if min != nil {
		s := strconv.FormatInt(*min, 10)
		l.MinMinor = &s
	}
	if max != nil {
		s := strconv.FormatInt(*max, 10)
		l.MaxMinor = &s
	}
	return l
}

func parseOptInt(text *string) *int64 {
	if text == nil {
		return nil
	}
	v, err := strconv.ParseInt(*text, 10, 64)
	if err != nil {
		return nil
	}
	return &v
}

// Min is the minimum, when set and well-formed.
func (l Limit) Min() *int64 { return parseOptInt(l.MinMinor) }

// Max is the maximum, when set and well-formed.
func (l Limit) Max() *int64 { return parseOptInt(l.MaxMinor) }

// Stricter is the stricter of two limits.
func (l Limit) Stricter(other Limit) Limit {
	pick := func(a, b *int64, larger bool) *int64 {
		switch {
		case a != nil && b != nil:
			if (*a > *b) == larger {
				return a
			}
			return b
		case a != nil:
			return a
		}
		return b
	}
	return NewLimit(pick(l.Min(), other.Min(), true), pick(l.Max(), other.Max(), false))
}

// GatewayFacts is everything evaluation needs to know at the moment it runs: the owner's
// gateways, the rates (for a stored intent: its locked quotes), FX settings, the settings route
// and the country → currency table.
type GatewayFacts struct {
	// Gateways are by config name.
	Gateways map[string]GatewayFact `json:"gateways"`
	// Rates are the rates.
	Rates []fx.Rate `json:"rates"`
	// FX is the rounding and markup.
	FX FxFacts `json:"fx"`
	// SettingsRoute is the 0.2 route (egypay.route setting, EGYPAY_ROUTE, else the default
	// gateway).
	SettingsRoute []string `json:"settings_route"`
	// CountryCurrency is country → currency (empty: the built-in table).
	CountryCurrency map[string]string `json:"country_currency"`
}

// FxFacts are the FX inputs of an evaluation.
type FxFacts struct {
	// Rounding is the rounding.
	Rounding fx.Rounding `json:"rounding"`
	// MarkupBps is the configured markup in basis points (a rule's wins).
	MarkupBps uint32 `json:"markup_bps"`
}

// FxFactsFrom are the facts of FX settings.
func FxFactsFrom(settings fx.Settings) FxFacts {
	return FxFacts{Rounding: settings.Rounding, MarkupBps: settings.MarkupBps}
}

// MarshalJSON writes markup_bps as a string.
func (f FxFacts) MarshalJSON() ([]byte, error) {
	rounding := f.Rounding
	if rounding == "" {
		rounding = fx.HalfUp
	}
	return gateway.MustJSON(map[string]any{"rounding": string(rounding),
		"markup_bps": strconv.FormatUint(uint64(f.MarkupBps), 10)}), nil
}

// UnmarshalJSON reads rounding (default half_up) and markup_bps (a string or a number).
func (f *FxFacts) UnmarshalJSON(data []byte) error {
	var raw struct {
		Rounding  *fx.Rounding `json:"rounding"`
		MarkupBps any          `json:"markup_bps"`
	}
	if err := gateway.UnmarshalJSON(data, &raw); err != nil {
		return err
	}
	out := FxFacts{Rounding: fx.HalfUp}
	if raw.Rounding != nil {
		out.Rounding = *raw.Rounding
	}
	switch v := raw.MarkupBps.(type) {
	case nil:
	case string:
		n, ok := parseU32(v)
		if !ok {
			return fmt.Errorf("markup_bps: `%s` is not a u32", v)
		}
		out.MarkupBps = n
	case json.Number:
		n, err := strconv.ParseUint(v.String(), 10, 32)
		if err != nil {
			return fmt.Errorf("markup_bps: not a u32")
		}
		out.MarkupBps = uint32(n)
	default:
		return fmt.Errorf("markup_bps: expected an integer string")
	}
	*f = out
	return nil
}

//go:embed country-currency.json
var countryCurrencyJSON []byte

var builtinCountryCurrency = sync.OnceValue(func() map[string]string {
	out := map[string]string{}
	_ = json.Unmarshal(countryCurrencyJSON, &out)
	return out
})

// LocalCurrency is the currency of country.
func (f GatewayFacts) LocalCurrency(country string) (string, bool) {
	if c, ok := f.CountryCurrency[country]; ok {
		return c, true
	}
	c, ok := builtinCountryCurrency()[country]
	return c, ok
}

func (f GatewayFacts) rateTable() *fx.RateTable { return fx.NewRateTable(f.Rates...) }

// Role is route or picker_only.
type Role string

// The roles.
const (
	// RoleRoute is tried by a routed checkout, in order.
	RoleRoute Role = "route"
	// RolePickerOnly is offered by the picker only (picker listed_then_configured).
	RolePickerOnly Role = "picker_only"
)

// RouteSource is where the route of a plan comes from: a matched route rule (Rule non-nil) or the
// rule set's default.
type RouteSource struct {
	// Rule is the matched route rule; nil: no route rule matched.
	Rule *RouteRule
}

// RouteRule is the route of a matched route rule.
type RouteRule struct {
	// ID is its id.
	ID string
	// Gateways are its entries.
	Gateways []RouteEntry
	// Currency is its default currency.
	Currency *CurrencyChoice
	// Fallback is what happens when every entry is unavailable.
	Fallback Fallback
	// Picker is the picker.
	Picker Picker
}

// MarshalJSON writes {"type": "rule", …} or {"type": "default"}.
func (s RouteSource) MarshalJSON() ([]byte, error) {
	if s.Rule == nil {
		return []byte(`{"type":"default"}`), nil
	}
	out := map[string]any{"type": "rule", "id": s.Rule.ID, "gateways": entriesValue(s.Rule.Gateways),
		"fallback": string(s.Rule.Fallback), "picker": string(s.Rule.Picker)}
	if s.Rule.Currency != nil {
		out["currency"] = string(*s.Rule.Currency)
	}
	return gateway.MustJSON(out), nil
}

// UnmarshalJSON reads the tagged form.
func (s *RouteSource) UnmarshalJSON(data []byte) error {
	value, err := gateway.DecodeJSON(data)
	if err != nil {
		return err
	}
	o, err := asObject(value, "route")
	if err != nil {
		return err
	}
	kind, err := o.str("type")
	if err != nil {
		return err
	}
	switch kind {
	case "default":
		*s = RouteSource{}
		return nil
	case "rule":
	default:
		return fmt.Errorf("route: unknown variant `%s`", kind)
	}
	r := RouteRule{}
	if r.ID, err = o.str("id"); err != nil {
		return err
	}
	if r.Gateways, err = decodeRouteEntries(o.m["gateways"]); err != nil {
		return err
	}
	if r.Currency, err = decodeCurrencyChoice(o, "currency"); err != nil {
		return err
	}
	if r.Fallback, err = enumOf(o, "fallback", FallbackNone, FallbackDefault); err != nil {
		return err
	}
	if r.Picker, err = enumOf(o, "picker", PickerListed, PickerListedThenConfigured); err != nil {
		return err
	}
	*s = RouteSource{Rule: &r}
	return nil
}

// TraceCondition is one condition's outcome, for the trace (the actual value is omitted for
// customer.id and metadata.*).
type TraceCondition struct {
	// Attr is the attribute.
	Attr string `json:"attr"`
	// Op is the operator.
	Op string `json:"op"`
	// Actual is the value it had (normalised), when not redacted.
	Actual any `json:"actual,omitempty"`
	// Result is the outcome.
	Result bool `json:"result"`
}

// TraceStep is one rule's outcome, for the trace.
type TraceStep struct {
	// Rule is the rule id.
	Rule string `json:"rule"`
	// Kind is route / constrain.
	Kind string `json:"kind"`
	// Matched is whether it matched.
	Matched bool `json:"matched"`
	// Skipped is why it wasn't evaluated (disabled, earlier_route_matched), in verbose traces.
	Skipped *string `json:"skipped,omitempty"`
	// Conditions are the leaf conditions.
	Conditions []TraceCondition `json:"conditions,omitempty"`
}

// ForcedCurrency is a currency forced by a constraint, with its id (JSON: [choice, rule]).
type ForcedCurrency struct {
	Choice CurrencyChoice
	Rule   string
}

// MarshalJSON writes [choice, rule].
func (f ForcedCurrency) MarshalJSON() ([]byte, error) {
	return gateway.MustJSON([]string{string(f.Choice), f.Rule}), nil
}

// UnmarshalJSON reads [choice, rule].
func (f *ForcedCurrency) UnmarshalJSON(data []byte) error {
	var pair []string
	if err := json.Unmarshal(data, &pair); err != nil {
		return err
	}
	if len(pair) != 2 {
		return fmt.Errorf("forced_currency must be [currency, rule]")
	}
	*f = ForcedCurrency{Choice: ParseCurrencyChoice(pair[0]), Rule: pair[1]}
	return nil
}

// Plan is steps 1–3 of the evaluation: what is stored on an intent. Optional sets are nil when
// absent (a non-nil empty set is present and empty).
type Plan struct {
	// RulesHash is the SHA-256 of the canonical merged rule set.
	RulesHash string `json:"rules_hash"`
	// Legacy: no rules and the settings route; routing behaves exactly as in 0.2.
	Legacy bool `json:"legacy"`
	// Route is the matched route rule, or the default.
	Route RouteSource `json:"route"`
	// Default is the default route (for fallback default and when no rule matched).
	Default DefaultRoute `json:"default"`
	// Constraints are the matched constraint ids, in evaluation order.
	Constraints []string `json:"constraints"`
	// Deny are the gateways denied, with the first constraint that denied them.
	Deny map[string]string `json:"deny"`
	// AllowOnly is the intersection of allow_only lists (nil: no constraint has one).
	AllowOnly []string `json:"allow_only"`
	// AllowMethods is the intersection of method allow-lists (nil: none).
	AllowMethods []string `json:"allow_methods"`
	// DenyMethods is the union of deny_methods.
	DenyMethods []string `json:"deny_methods"`
	// ForcedCurrency is a currency forced by a constraint, with its id.
	ForcedCurrency *ForcedCurrency `json:"forced_currency"`
	// Surcharge is a surcharge override from the first matching constraint that has one.
	Surcharge []SurchargeSpec `json:"surcharge"`
	// MarkupBps is an FX markup from the matching rules (constraint first, then the route rule).
	MarkupBps *uint32 `json:"markup_bps"`
	// CountrySensitive: the route rule says the country decides the price.
	CountrySensitive bool `json:"country_sensitive"`
	// Tags are the tags of every matched rule.
	Tags []string `json:"tags"`
	// Country is the resolved country.
	Country CountryResolution `json:"country"`
	// Context is the redacted context.
	Context map[string]any `json:"context"`
	// Steps are the rules' outcomes.
	Steps []TraceStep `json:"steps"`
}

// UnmarshalJSON reads a stored plan (surcharge specs are read leniently, as stored).
func (p *Plan) UnmarshalJSON(data []byte) error {
	type plain Plan
	var raw struct {
		plain
		Surcharge json.RawMessage `json:"surcharge"`
	}
	if err := gateway.UnmarshalJSON(data, &raw); err != nil {
		return err
	}
	out := Plan(raw.plain)
	out.Surcharge = nil
	if len(raw.Surcharge) > 0 && string(raw.Surcharge) != "null" {
		value, err := gateway.DecodeJSON(raw.Surcharge)
		if err != nil {
			return err
		}
		action, err := decodeAction(map[string]any{"surcharge": value})
		if err != nil {
			return err
		}
		out.Surcharge = action.Surcharge
	}
	*p = out
	return nil
}

// FixedCurrencies is every presentment currency the plan names explicitly (not base, not local),
// sorted.
func (p Plan) FixedCurrencies() []string {
	var out []string
	add := func(c *CurrencyChoice) {
		if c != nil {
			if code, ok := c.Code(); ok {
				out = append(out, code)
			}
		}
	}
	if p.ForcedCurrency != nil {
		choice := p.ForcedCurrency.Choice
		add(&choice)
	}
	if p.Route.Rule != nil {
		add(p.Route.Rule.Currency)
		for _, entry := range p.Route.Rule.Gateways {
			add(entry.Currency)
			if entry.CurrencyFallback != nil {
				out = append(out, asciiUpper(*entry.CurrencyFallback))
			}
		}
	}
	for _, entry := range p.Default.Gateways {
		add(entry.Currency)
	}
	return sortedSet(out)
}

// Candidate is a gateway of a decision.
type Candidate struct {
	// Gateway is the gateway.
	Gateway string `json:"gateway"`
	// Role is route or picker_only.
	Role Role `json:"role"`
	// Methods are the method kinds offered through it (empty: the gateway's own, unknown here).
	Methods []string `json:"methods"`
	// Currency is the presentment currency.
	Currency string `json:"currency"`
	// Amount is the presentment amount (before any surcharge), when computed.
	Amount *gateway.Money `json:"amount,omitempty"`
	// Rate is the rate used, when converted.
	Rate *fx.Rate `json:"rate,omitempty"`
	// Quote is the locked quote's reference, for a stored intent.
	Quote *string `json:"quote,omitempty"`
	// Label is the route entry's label.
	Label *string `json:"label,omitempty"`
	// Available is whether it can be used.
	Available bool `json:"available"`
	// Reason is why not (closed vocabulary: denied_by:<rule>, not_in_allow_only, not_configured,
	// disabled, circuit_open, currency_unsupported:<CUR>, method_unavailable, below_minimum,
	// above_maximum, rate_not_found, amount_too_small).
	Reason *string `json:"reason,omitempty"`
}

// Decision is the routing decision: candidates in order, what was dropped and why, and the
// trace.
type Decision struct {
	// RulesHash is the SHA-256 of the canonical merged rule set.
	RulesHash string `json:"rules_hash"`
	// RouteRule is the matched route rule (nil: the default route).
	RouteRule *string `json:"route_rule"`
	// Constraints are the matched constraints.
	Constraints []string `json:"constraints"`
	// Candidates are the usable gateways, route role first.
	Candidates []Candidate `json:"candidates"`
	// Dropped are the gateways that were considered and dropped.
	Dropped []Candidate `json:"dropped"`
	// FallbackUsed: the route's fallback default was used.
	FallbackUsed bool `json:"fallback_used"`
	// Error is no_gateway when no route candidate is usable.
	Error *string `json:"error"`
	// CountrySensitive: the route rule says the country decides the price.
	CountrySensitive bool `json:"country_sensitive"`
	// Tags are the tags of the matched rules.
	Tags []string `json:"tags"`
	// Country is the resolved country.
	Country CountryResolution `json:"country"`
	// Context is the redacted context.
	Context map[string]any `json:"context"`
	// Steps are the rules' outcomes.
	Steps []TraceStep `json:"steps"`
	// Legacy: no rules; routing behaves exactly as in 0.2.
	Legacy bool `json:"legacy"`
}

// Route is the candidates a routed checkout tries, in order.
func (d Decision) Route() []Candidate {
	var out []Candidate
	for _, c := range d.Candidates {
		if c.Role == RoleRoute {
			out = append(out, c)
		}
	}
	return out
}

// Candidate is the candidate for gateway.
func (d Decision) Candidate(gatewayName string) *Candidate {
	for i := range d.Candidates {
		if d.Candidates[i].Gateway == gatewayName {
			return &d.Candidates[i]
		}
	}
	return nil
}

// Trace is the trace as JSON (the §5.7 shape).
func (d Decision) Trace() map[string]any {
	return map[string]any{
		"rules_hash":         d.RulesHash,
		"context":            d.Context,
		"country_resolution": d.Country,
		"steps":              d.Steps,
		"route":              map[string]any{"rule": d.RouteRule, "fallback_used": d.FallbackUsed},
		"candidates":         d.Candidates,
		"dropped":            d.Dropped,
		"error":              d.Error,
	}
}

// EvaluateOptions are the options of an evaluation.
type EvaluateOptions struct {
	// Verbose records rules that weren't evaluated (disabled, after the first route match).
	Verbose bool
}

func intersect(existing []string, set []string) []string {
	if existing == nil {
		return set
	}
	out := []string{}
	for _, item := range existing {
		if contains(set, item) {
			out = append(out, item)
		}
	}
	return out
}

func lowerAll(items []string) []string {
	out := make([]string, 0, len(items))
	for _, item := range items {
		out = append(out, asciiLower(item))
	}
	return out
}

// PlanFor runs steps 1–3: match the rules against the context.
func PlanFor(rules MergedRules, context *RoutingContext, now time.Time, options EvaluateOptions) Plan {
	country := context.ResolveCountry()
	plan := Plan{
		RulesHash:   rules.Hash(),
		Legacy:      rules.IsLegacy(),
		Default:     rules.Default,
		Constraints: []string{},
		Deny:        map[string]string{},
		DenyMethods: []string{},
		Tags:        []string{},
		Country:     country,
		Context:     context.Redacted(),
		Steps:       []TraceStep{},
	}
	var constraintMarkup, routeMarkup *uint32
	routed := false
	skip := func(rule Rule, kind, why string) {
		if options.Verbose {
			plan.Steps = append(plan.Steps, TraceStep{Rule: rule.ID, Kind: kind, Skipped: &why})
		}
	}
	for _, merged := range rules.Rules {
		rule := merged.Rule
		if !rule.Enabled {
			skip(rule, string(rule.Kind), "disabled")
			continue
		}
		if rule.Kind == KindRoute && routed {
			skip(rule, "route", "earlier_route_matched")
			continue
		}
		var conditions []TraceCondition
		matched := rule.When == nil || matches(*rule.When, context, country, now, &conditions)
		plan.Steps = append(plan.Steps, TraceStep{Rule: rule.ID, Kind: string(rule.Kind), Matched: matched,
			Conditions: conditions})
		if !matched {
			continue
		}
		then := rule.Then
		plan.Tags = append(plan.Tags, then.Tags...)
		switch rule.Kind {
		case KindConstrain:
			plan.Constraints = append(plan.Constraints, rule.ID)
			for _, g := range then.Deny {
				if _, ok := plan.Deny[g]; !ok {
					plan.Deny[g] = rule.ID
				}
			}
			if len(then.AllowOnly) > 0 {
				plan.AllowOnly = intersect(plan.AllowOnly, sortedSet(then.AllowOnly))
			}
			if then.Methods != nil {
				plan.AllowMethods = intersect(plan.AllowMethods, sortedSet(lowerAll(then.Methods)))
			}
			plan.DenyMethods = sortedSet(append(plan.DenyMethods, lowerAll(then.DenyMethods)...))
			if plan.ForcedCurrency == nil && then.Currency != nil {
				plan.ForcedCurrency = &ForcedCurrency{Choice: *then.Currency, Rule: rule.ID}
			}
			if plan.Surcharge == nil && then.Surcharge != nil {
				plan.Surcharge = append([]SurchargeSpec{}, then.Surcharge...)
			}
			if constraintMarkup == nil {
				if m, ok := then.Markup(); ok {
					constraintMarkup = &m
				}
			}
		case KindRoute:
			routed = true
			fallback := FallbackNone
			if then.Fallback != nil {
				fallback = *then.Fallback
			}
			picker := PickerListed
			if then.Picker != nil {
				picker = *then.Picker
			}
			plan.Route = RouteSource{Rule: &RouteRule{ID: rule.ID, Gateways: append([]RouteEntry{}, then.Gateways...),
				Currency: then.Currency, Fallback: fallback, Picker: picker}}
			plan.CountrySensitive = then.CountrySensitive
			routeMarkup = nil
			if m, ok := then.Markup(); ok {
				routeMarkup = &m
			}
		}
	}
	plan.MarkupBps = constraintMarkup
	if plan.MarkupBps == nil {
		plan.MarkupBps = routeMarkup
	}
	return plan
}

// Refilter runs steps 4–6: filter the plan's candidates with the facts of the moment.
func Refilter(plan Plan, context *RoutingContext, facts GatewayFacts) Decision {
	decision := Decision{
		RulesHash:        plan.RulesHash,
		Constraints:      append([]string{}, plan.Constraints...),
		Candidates:       []Candidate{},
		Dropped:          []Candidate{},
		CountrySensitive: plan.CountrySensitive,
		Tags:             append([]string{}, plan.Tags...),
		Country:          plan.Country,
		Context:          plan.Context,
		Steps:            append([]TraceStep{}, plan.Steps...),
		Legacy:           plan.Legacy,
	}
	var entries []RouteEntry
	var routeCurrency *CurrencyChoice
	fallback := FallbackNone
	var picker Picker
	if r := plan.Route.Rule; r != nil {
		id := r.ID
		decision.RouteRule = &id
		entries, routeCurrency, fallback, picker = r.Gateways, r.Currency, r.Fallback, r.Picker
	} else {
		entries, picker = defaultEntries(plan, facts)
	}
	f := filter{plan: plan, context: context, facts: facts, rates: facts.rateTable()}
	f.run(entries, routeCurrency, picker, &decision)
	if !hasRoute(decision.Candidates) && fallback == FallbackDefault {
		decision.FallbackUsed = true
		fallbackDecision := decision
		fallbackDecision.Candidates = []Candidate{}
		fallbackDecision.Dropped = append([]Candidate{}, decision.Dropped...)
		entries, picker := defaultEntries(plan, facts)
		f.run(entries, nil, picker, &fallbackDecision)
		decision.Candidates = fallbackDecision.Candidates
		decision.Dropped = fallbackDecision.Dropped
	}
	if !hasRoute(decision.Candidates) {
		noGateway := "no_gateway"
		decision.Error = &noGateway
	}
	return decision
}

func hasRoute(candidates []Candidate) bool {
	for _, c := range candidates {
		if c.Role == RoleRoute {
			return true
		}
	}
	return false
}

// Evaluate runs steps 1–6 in one go.
func Evaluate(rules MergedRules, context *RoutingContext, facts GatewayFacts, now time.Time, options EvaluateOptions) Decision {
	return Refilter(PlanFor(rules, context, now, options), context, facts)
}

func defaultEntries(plan Plan, facts GatewayFacts) ([]RouteEntry, Picker) {
	def := plan.Default
	picker := PickerListedThenConfigured
	if def.Picker != nil {
		picker = *def.Picker
	}
	switch def.Use {
	case UseSettingsRoute:
		entries := make([]RouteEntry, 0, len(facts.SettingsRoute))
		for _, name := range facts.SettingsRoute {
			entries = append(entries, NewRouteEntry(name))
		}
		return entries, picker
	case UseGateways:
		return def.Gateways, picker
	}
	return nil, picker
}

type filter struct {
	plan    Plan
	context *RoutingContext
	facts   GatewayFacts
	rates   *fx.RateTable
}

func (f filter) run(entries []RouteEntry, routeCurrency *CurrencyChoice, picker Picker, decision *Decision) {
	type item struct {
		entry    RouteEntry
		role     Role
		currency *CurrencyChoice
	}
	seen := map[string]bool{}
	var all []item
	for _, entry := range entries {
		if !seen[entry.Gateway] {
			seen[entry.Gateway] = true
			currency := entry.Currency
			if currency == nil {
				currency = routeCurrency
			}
			all = append(all, item{entry, RoleRoute, currency})
		}
	}
	if picker == PickerListedThenConfigured {
		names := make([]string, 0, len(f.facts.Gateways))
		for name := range f.facts.Gateways {
			names = append(names, name)
		}
		sort.Strings(names)
		for _, name := range names {
			if !seen[name] {
				seen[name] = true
				all = append(all, item{NewRouteEntry(name), RolePickerOnly, nil})
			}
		}
	}
	for _, it := range all {
		candidate := f.candidate(it.entry, it.role, it.currency)
		if candidate.Available {
			decision.Candidates = append(decision.Candidates, candidate)
		} else {
			decision.Dropped = append(decision.Dropped, candidate)
		}
	}
}

func (f filter) candidate(entry RouteEntry, role Role, entryCurrency *CurrencyChoice) Candidate {
	base := f.context.Amount
	candidate := Candidate{Gateway: entry.Gateway, Role: role, Methods: []string{},
		Currency: base.Currency.Code(), Label: entry.Label}
	drop := func(reason string) Candidate {
		candidate.Reason = &reason
		return candidate
	}
	if rule, ok := f.plan.Deny[entry.Gateway]; ok {
		return drop("denied_by:" + rule)
	}
	if f.plan.AllowOnly != nil && !contains(f.plan.AllowOnly, entry.Gateway) {
		return drop("not_in_allow_only")
	}
	fact, ok := f.facts.Gateways[entry.Gateway]
	if !ok || !fact.Configured {
		return drop("not_configured")
	}
	if candidate.Label == nil {
		candidate.Label = fact.Label
	}
	if !fact.Enabled {
		return drop("disabled")
	}
	if fact.CircuitOpen {
		return drop("circuit_open")
	}
	// The presentment currency: a constraint forces, else the entry, else the route, else base.
	choice := CurrencyBase
	if f.plan.ForcedCurrency != nil {
		choice = f.plan.ForcedCurrency.Choice
	} else if entryCurrency != nil {
		choice = *entryCurrency
	}
	var currency string
	switch choice {
	case CurrencyBase:
		currency = base.Currency.Code()
	case CurrencyLocal:
		var local *string
		if f.plan.Country.Value != nil {
			if c, ok := f.facts.LocalCurrency(*f.plan.Country.Value); ok {
				local = &c
			}
		}
		switch {
		case local != nil && fact.Takes(*local):
			currency = *local
		case entry.CurrencyFallback != nil:
			currency = asciiUpper(*entry.CurrencyFallback)
		case local != nil:
			currency = *local
		default:
			currency = base.Currency.Code()
		}
	default:
		currency = string(choice)
	}
	candidate.Currency = currency
	if !fact.Takes(currency) {
		return drop("currency_unsupported:" + currency)
	}
	// Methods: the entry's (else the gateway's) ∩ allow-lists − denials, in this currency, ∩
	// the requested ones. A gateway with no known methods and no listed ones offers its own.
	offered := lowerAll(fact.Methods)
	requested := []string{}
	for _, m := range f.context.Methods {
		if m = asciiLower(strings.TrimSpace(m)); m != "" {
			requested = append(requested, m)
		}
	}
	unknown := len(offered) == 0 && entry.Methods == nil
	var methods []string
	switch {
	case unknown:
		methods = append([]string{}, requested...)
	case entry.Methods != nil:
		for _, m := range lowerAll(entry.Methods) {
			if len(offered) == 0 || contains(offered, m) {
				methods = append(methods, m)
			}
		}
	default:
		methods = append([]string{}, offered...)
	}
	keep := func(pred func(string) bool) {
		out := []string{}
		for _, m := range methods {
			if pred(m) {
				out = append(out, m)
			}
		}
		methods = out
	}
	if f.plan.AllowMethods != nil {
		keep(func(m string) bool { return contains(f.plan.AllowMethods, m) })
	}
	keep(func(m string) bool { return !contains(f.plan.DenyMethods, m) })
	keep(func(m string) bool {
		list, ok := fact.MethodCurrencies[m]
		if !ok {
			return true
		}
		for _, c := range list {
			if asciiEqualFold(c, currency) {
				return true
			}
		}
		return false
	})
	if len(requested) > 0 {
		keep(func(m string) bool { return contains(requested, m) })
	}
	if len(methods) == 0 && !(unknown && len(requested) == 0) {
		return drop("method_unavailable")
	}
	candidate.Methods = methods
	// The amount, converted once with the gateway's step.
	to, err := gateway.ParseCurrency(currency)
	if err != nil {
		return drop("currency_unsupported:" + currency)
	}
	rate := f.rates.Find(base.Currency, to)
	if rate == nil {
		return drop("rate_not_found")
	}
	var markup uint32
	if to != base.Currency {
		markup = f.facts.FX.MarkupBps
		if f.plan.MarkupBps != nil {
			markup = *f.plan.MarkupBps
		}
	}
	rounding := f.facts.FX.Rounding
	if rounding == "" {
		rounding = fx.HalfUp
	}
	amount, err := fx.Convert(base, *rate, rounding, markup, fact.Step(currency))
	if err != nil {
		return drop(err.Error())
	}
	if to != base.Currency {
		candidate.Rate = rate
	}
	candidate.Amount = &amount
	if limit, ok := fact.Limits[currency]; ok {
		if min := limit.Min(); min != nil && amount.Minor < *min {
			return drop("below_minimum")
		}
		if max := limit.Max(); max != nil && amount.Minor > *max {
			return drop("above_maximum")
		}
	}
	candidate.Available = true
	return candidate
}

// matches evaluates a condition tree, recording leaf outcomes.
func matches(condition Condition, context *RoutingContext, country CountryResolution, now time.Time, trace *[]TraceCondition) bool {
	switch condition.Kind {
	case CondAll:
		for _, child := range condition.Children {
			if !matches(child, context, country, now, trace) {
				return false
			}
		}
		return true
	case CondAny:
		for _, child := range condition.Children {
			if matches(child, context, country, now, trace) {
				return true
			}
		}
		return false
	case CondNot:
		if len(condition.Children) == 0 {
			return true
		}
		return !matches(condition.Children[0], context, country, now, trace)
	}
	leaf := condition.Leaf
	if leaf == nil {
		return false
	}
	var actual *attrValue
	if leaf.Attr != "now" {
		actual = context.value(leaf.Attr, country)
	}
	result := leafMatches(*leaf, actual, now)
	tc := TraceCondition{Attr: leaf.Attr, Op: string(leaf.Op), Result: result}
	switch {
	case isRedactedAttribute(leaf.Attr):
	case leaf.Attr == "now":
		tc.Actual = now.UTC().Format(time.RFC3339Nano)
	case actual != nil:
		tc.Actual = attrJSON(*actual)
	}
	*trace = append(*trace, tc)
	return result
}

func attrJSON(v attrValue) any {
	switch v.kind {
	case attrBool:
		return v.flag
	case attrSet:
		return strList(v.set)
	case attrMoney:
		return map[string]any{"minor": strconv.FormatInt(v.money.Minor, 10), "currency": v.money.Currency.Code()}
	}
	return v.text
}

// operand normalises a rule operand the way the attribute is normalised.
func operand(attr, value string) string {
	switch {
	case isCountryAttribute(attr) || attr == "currency":
		return asciiUpper(strings.TrimSpace(value))
	case isLowercaseAttribute(attr):
		return asciiLower(strings.TrimSpace(value))
	}
	return value
}

func disjoint(a, b []string) bool {
	for _, item := range a {
		if contains(b, item) {
			return false
		}
	}
	return true
}

// leafMatches evaluates one leaf. A missing attribute makes every operator false except missing
// (and any).
func leafMatches(leaf Leaf, actual *attrValue, now time.Time) bool {
	switch leaf.Op {
	case OpAny:
		return true
	case OpMissing:
		return leaf.Attr != "now" && actual == nil
	case OpTime:
		return timeMatches(leaf, now)
	}
	if actual == nil {
		return false
	}
	values := make([]string, 0, len(leaf.Values))
	for _, v := range leaf.Values {
		values = append(values, operand(leaf.Attr, v))
	}
	values = sortedSet(values)
	switch {
	case leaf.Op == OpExists:
		return true
	case (leaf.Op == OpEq || leaf.Op == OpNe) && actual.kind == attrText:
		s, ok := leaf.Value.(string)
		equal := ok && operand(leaf.Attr, s) == actual.text
		return (leaf.Op == OpEq) == equal
	case (leaf.Op == OpEq || leaf.Op == OpNe) && actual.kind == attrBool:
		b, ok := leaf.Value.(bool)
		equal := ok && b == actual.flag
		return (leaf.Op == OpEq) == equal
	case leaf.Op == OpIn && actual.kind == attrText:
		return contains(values, actual.text)
	case leaf.Op == OpNotIn && actual.kind == attrText:
		return !contains(values, actual.text)
	case (leaf.Op == OpIn || leaf.Op == OpIntersects) && actual.kind == attrSet:
		return !disjoint(actual.set, values)
	case (leaf.Op == OpNotIn || leaf.Op == OpDisjoint) && actual.kind == attrSet:
		return disjoint(actual.set, values)
	case leaf.Op == OpContainsAll && actual.kind == attrSet:
		for _, v := range values {
			if !contains(actual.set, v) {
				return false
			}
		}
		return true
	case leaf.Op == OpBetween && actual.kind == attrMoney:
		return between(leaf, actual.money)
	}
	return false
}

func between(leaf Leaf, amount gateway.Money) bool {
	code := amount.Currency.Code()
	for _, b := range []struct {
		spec  *MoneySpec
		isMin bool
	}{{leaf.Min, true}, {leaf.Max, false}} {
		if b.spec == nil {
			continue
		}
		if !asciiEqualFold(strings.TrimSpace(b.spec.Currency), code) {
			return false
		}
		minor, ok := b.spec.MinorUnits()
		if !ok {
			return false
		}
		inside := amount.Minor < minor
		if b.isMin {
			inside = amount.Minor >= minor
		}
		if !inside {
			return false
		}
	}
	return true
}

func parseHHMM(text string) (int, bool) {
	hoursText, minutesText, ok := strings.Cut(text, ":")
	if !ok {
		return 0, false
	}
	hours, err1 := strconv.ParseInt(hoursText, 10, 32)
	minutes, err2 := strconv.ParseInt(minutesText, 10, 32)
	if err1 != nil || err2 != nil {
		return 0, false
	}
	if hours < 0 || hours > 24 || minutes < 0 || minutes >= 60 || hours*60+minutes > 24*60 {
		return 0, false
	}
	return int(hours*60 + minutes), true
}

var weekdayNames = [...]string{"sun", "mon", "tue", "wed", "thu", "fri", "sat"}

// loadZone is an IANA zone by name (the empty name and "Local", which Go would accept, are not
// zones).
func loadZone(name string) (*time.Location, bool) {
	if name == "" || name == "Local" {
		return nil, false
	}
	loc, err := time.LoadLocation(name)
	return loc, err == nil
}

// IsTimeZone reports whether tz is a known IANA zone.
func IsTimeZone(tz string) bool {
	_, ok := loadZone(tz)
	return ok
}

func timeMatches(leaf Leaf, now time.Time) bool {
	if leaf.TZ == nil {
		return false
	}
	zone, ok := loadZone(*leaf.TZ)
	if !ok {
		return false
	}
	local := now.In(zone)
	minute := local.Hour()*60 + local.Minute()
	from, to := 0, 24*60
	if leaf.From != nil {
		if from, ok = parseHHMM(*leaf.From); !ok {
			return false
		}
	}
	if leaf.To != nil {
		if to, ok = parseHHMM(*leaf.To); !ok {
			return false
		}
	}
	today := weekdayNames[local.Weekday()]
	yesterday := weekdayNames[(local.Weekday()+6)%7]
	dayListed := func(day string) bool { return leaf.Days == nil || contains(leaf.Days, day) }
	if from <= to {
		return dayListed(today) && minute >= from && minute < to
	}
	// Spans midnight: the window belongs to the day it starts.
	return (dayListed(today) && minute >= from) || (dayListed(yesterday) && minute < to)
}
