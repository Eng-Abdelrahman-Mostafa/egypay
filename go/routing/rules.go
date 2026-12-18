package routing

import (
	"fmt"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// RuleSet is a rule set: rules plus what happens when no route rule matches. Its JSON form is
// spec/schemas/routing-rule-set.schema.json; parsing is strict (unknown fields, missing required
// fields and unknown enum values are errors).
type RuleSet struct {
	// Version is always "1".
	Version string
	// Rules are the rules (and tenant patches), in source order.
	Rules []RuleEntry
	// Default is what happens when no route rule matches (nil: the settings route).
	Default *DefaultRoute
}

// NewRuleSet is an empty rule set (0.2 behaviour).
func NewRuleSet() RuleSet { return RuleSet{Version: "1", Rules: []RuleEntry{}} }

// ParseRuleSet parses a rule set from JSON text and checks its shape; a config error when it
// doesn't match the schema.
func ParseRuleSet(text []byte) (RuleSet, error) {
	value, err := gateway.DecodeJSON(text)
	if err != nil {
		return RuleSet{}, gateway.ErrConfig("invalid routing rules: %v", err)
	}
	return RuleSetFromValue(value)
}

// RuleSetFromValue parses a rule set from a generic JSON value and checks its shape.
func RuleSetFromValue(value any) (RuleSet, error) {
	set, err := decodeRuleSet(value)
	if err != nil {
		return RuleSet{}, gateway.ErrConfig("invalid routing rules: %v", err)
	}
	if err := set.CheckShape(); err != nil {
		return RuleSet{}, err
	}
	return set, nil
}

// FullRules are the full rules (patches excluded).
func (s RuleSet) FullRules() []*Rule {
	var out []*Rule
	for _, entry := range s.Rules {
		if entry.Rule != nil {
			out = append(out, entry.Rule)
		}
	}
	return out
}

// CheckShape runs the structural checks JSON Schema expresses and a typed parse can't.
func (s RuleSet) CheckShape() error {
	if s.Version != "1" {
		return gateway.ErrConfig("routing rules version `%s` is not supported (expected \"1\")", s.Version)
	}
	for _, entry := range s.Rules {
		if entry.Rule != nil {
			if err := entry.Rule.CheckShape(); err != nil {
				return err
			}
		}
	}
	if s.Default != nil && s.Default.Use == UseGateways && len(s.Default.Gateways) == 0 {
		return gateway.ErrConfig("a `default` with `use: gateways` needs `gateways`")
	}
	return nil
}

// RuleEntry is a rule, or a tenant's patch that only switches a rule of the same id on or off
// (exactly one is set).
type RuleEntry struct {
	Rule  *Rule
	Patch *RulePatch
}

// ID is the rule's (or patch's) id.
func (e RuleEntry) ID() string {
	if e.Rule != nil {
		return e.Rule.ID
	}
	if e.Patch != nil {
		return e.Patch.ID
	}
	return ""
}

// RulePatch is a tenant's switch for an inherited rule: {"id": "x", "enabled": false}.
type RulePatch struct {
	ID      string `json:"id"`
	Enabled bool   `json:"enabled"`
}

// RuleKind is route or constrain.
type RuleKind string

// The rule kinds.
const (
	// KindRoute decides the ordered candidates; the first matching route rule wins.
	KindRoute RuleKind = "route"
	// KindConstrain narrows them; every matching constraint applies.
	KindConstrain RuleKind = "constrain"
)

// Rule is one rule.
type Rule struct {
	// ID matches [a-z0-9][a-z0-9._-]{0,63}.
	ID string
	// Description is what it's for.
	Description *string
	// Kind is route (first match decides the gateways) or constrain (every match applies).
	Kind RuleKind
	// Priority: higher runs first (an integer, written as a string in JSON).
	Priority int64
	// Enabled is whether it applies (default true).
	Enabled bool
	// Locked, on a central rule: tenants can't override or disable it, and it sorts before
	// theirs.
	Locked bool
	// When is when it matches (nil: always).
	When *Condition
	// Then is what it does.
	Then Action
}

// NewRule is an enabled rule of kind with no condition and no action.
func NewRule(id string, kind RuleKind) Rule {
	return Rule{ID: id, Kind: kind, Enabled: true}
}

// CheckShape runs the rule's structural checks.
func (r Rule) CheckShape() error {
	if !isRuleID(r.ID) {
		return gateway.ErrConfig("routing rule id `%s` must match [a-z0-9][a-z0-9._-]{0,63}", r.ID)
	}
	then := r.Then
	var names []string
	for _, entry := range then.Gateways {
		names = append(names, entry.Gateway)
	}
	names = append(append(names, then.Deny...), then.AllowOnly...)
	for _, name := range names {
		if !isGatewayName(name) {
			return gateway.ErrConfig("rule `%s`: `%s` is not a gateway name", r.ID, name)
		}
	}
	switch r.Kind {
	case KindRoute:
		if len(then.Gateways) == 0 {
			return gateway.ErrConfig("route rule `%s` needs `then.gateways`", r.ID)
		}
		if len(then.Deny) > 0 || len(then.AllowOnly) > 0 || len(then.DenyMethods) > 0 || then.Surcharge != nil {
			return gateway.ErrConfig("route rule `%s` can't use deny, allow_only, deny_methods or surcharge (use a constrain rule)", r.ID)
		}
	case KindConstrain:
		if len(then.Gateways) > 0 || then.Fallback != nil || then.Picker != nil {
			return gateway.ErrConfig("constrain rule `%s` can't use gateways, fallback or picker (use a route rule)", r.ID)
		}
	}
	if r.When != nil {
		return r.When.checkShape()
	}
	return nil
}

func isLowerDigit(b byte) bool { return b >= 'a' && b <= 'z' || b >= '0' && b <= '9' }

func isRuleID(id string) bool {
	if id == "" || len(id) > 64 || !isLowerDigit(id[0]) {
		return false
	}
	for i := 1; i < len(id); i++ {
		if b := id[i]; !isLowerDigit(b) && b != '.' && b != '_' && b != '-' {
			return false
		}
	}
	return true
}

func isGatewayName(name string) bool {
	if name == "" || len(name) > 64 || !isLowerDigit(name[0]) {
		return false
	}
	for i := 1; i < len(name); i++ {
		if b := name[i]; !isLowerDigit(b) && b != '_' && b != '-' {
			return false
		}
	}
	return true
}

// ConditionKind is the kind of a condition node.
type ConditionKind int

// The condition kinds.
const (
	// CondLeaf is one comparison.
	CondLeaf ConditionKind = iota
	// CondAll holds when every child holds (all: [] is true).
	CondAll
	// CondAny holds when at least one child holds (any: [] is false).
	CondAny
	// CondNot holds when its one child doesn't (after the missing-attribute rule applied to it).
	CondNot
)

// Condition is a condition tree: all, any, not, or a leaf.
type Condition struct {
	Kind ConditionKind
	// Children of all / any, or the one child of not.
	Children []Condition
	// Leaf of a leaf node.
	Leaf *Leaf
}

// All is a condition that holds when every child holds.
func All(children ...Condition) Condition {
	return Condition{Kind: CondAll, Children: append([]Condition{}, children...)}
}

// AnyOf is a condition that holds when one child holds.
func AnyOf(children ...Condition) Condition {
	return Condition{Kind: CondAny, Children: append([]Condition{}, children...)}
}

// Not is a condition that holds when child doesn't.
func Not(child Condition) Condition { return Condition{Kind: CondNot, Children: []Condition{child}} }

func (c Condition) checkShape() error {
	switch c.Kind {
	case CondLeaf:
		if c.Leaf != nil {
			return c.Leaf.checkShape()
		}
		return nil
	default:
		for _, child := range c.Children {
			if err := child.checkShape(); err != nil {
				return err
			}
		}
		return nil
	}
}

// Op is a comparison operator.
type Op string

// The operators.
const (
	// OpEq: equal.
	OpEq Op = "eq"
	// OpNe: present and not equal.
	OpNe Op = "ne"
	// OpIn: the value is in values.
	OpIn Op = "in"
	// OpNotIn: present and not in values.
	OpNotIn Op = "not_in"
	// OpIntersects: the set shares an element with values.
	OpIntersects Op = "intersects"
	// OpDisjoint: present and shares none.
	OpDisjoint Op = "disjoint"
	// OpContainsAll: the set holds every one of values.
	OpContainsAll Op = "contains_all"
	// OpBetween: min ≤ amount < max, same currency only.
	OpBetween Op = "between"
	// OpExists: the attribute has a value.
	OpExists Op = "exists"
	// OpMissing: the attribute has no value (the only operator true for a missing attribute).
	OpMissing Op = "missing"
	// OpAny: always true.
	OpAny Op = "any"
	// OpTime: now in a weekly window.
	OpTime Op = "time"
)

// Operators are the operator wire names.
var Operators = []Op{OpEq, OpNe, OpIn, OpNotIn, OpIntersects, OpDisjoint, OpContainsAll, OpBetween, OpExists, OpMissing, OpAny, OpTime}

func (o Op) valid() bool {
	for _, known := range Operators {
		if o == known {
			return true
		}
	}
	return false
}

// Leaf is a comparison of one context attribute. Optional slices are nil when absent (an empty
// non-nil slice is present and empty).
type Leaf struct {
	// Attr is the attribute (customer.country, amount, metadata.<key>, …).
	Attr string
	// Op is the operator.
	Op Op
	// Value, for eq / ne: a string or a boolean (nil: absent).
	Value any
	// Values, for in, not_in, intersects, disjoint, contains_all.
	Values []string
	// Min, for between (inclusive).
	Min *MoneySpec
	// Max, for between (exclusive).
	Max *MoneySpec
	// Days, for time: mon … sun.
	Days []string
	// From, for time: HH:MM, inclusive.
	From *string
	// To, for time: HH:MM, exclusive (before From: the window spans midnight).
	To *string
	// TZ, for time: an IANA zone.
	TZ *string
}

func (l Leaf) checkShape() error {
	bad := func(what string) error {
		return gateway.ErrConfig("condition on `%s` with `%s`: %s", l.Attr, l.Op, what)
	}
	switch l.Op {
	case OpEq, OpNe:
		switch l.Value.(type) {
		case string, bool:
		default:
			return bad("needs a string or boolean `value`")
		}
	case OpIn, OpNotIn, OpIntersects, OpDisjoint, OpContainsAll:
		if len(l.Values) == 0 {
			return bad("needs a non-empty `values`")
		}
	case OpBetween:
		if l.Min == nil && l.Max == nil {
			return bad("needs `min` or `max`")
		}
	case OpTime:
		if l.TZ == nil {
			return bad("needs `tz`")
		}
		if l.Attr != "now" {
			return bad("applies only to `now`")
		}
	}
	return nil
}

// MoneySpec is an amount in a rule: minor units as a decimal string, and the currency.
type MoneySpec struct {
	// Minor is the minor units (a decimal string).
	Minor string
	// Currency is the ISO 4217 code.
	Currency string
}

// NewMoneySpec is minor units of currency.
func NewMoneySpec(minor int64, currency string) MoneySpec {
	return MoneySpec{Minor: fmt.Sprint(minor), Currency: currency}
}

// MinorUnits is the amount, when well-formed (digits only).
func (m MoneySpec) MinorUnits() (int64, bool) {
	text := strings.TrimSpace(m.Minor)
	if text == "" {
		return 0, false
	}
	var out int64
	for i := 0; i < len(text); i++ {
		c := text[i]
		if c < '0' || c > '9' {
			return 0, false
		}
		if out > (1<<63-1-int64(c-'0'))/10 {
			return 0, false
		}
		out = out*10 + int64(c-'0')
	}
	return out, true
}

// Action is what a rule does. Optional slices are nil when absent.
type Action struct {
	// Gateways (route): the ordered gateways.
	Gateways []RouteEntry
	// Fallback (route): when every listed gateway is unavailable, fail (none, default) or
	// continue with the default route (default).
	Fallback *Fallback
	// Picker (route): what the picker shows (listed, default for rules; listed_then_configured).
	Picker *Picker
	// Currency: route (default for entries) or constrain (forces): base, local or an ISO code.
	Currency *CurrencyChoice
	// Deny (constrain): gateways removed.
	Deny []string
	// AllowOnly (constrain): only these gateways remain.
	AllowOnly []string
	// Methods (constrain): method allow-list (intersected with the entries'); nil: absent.
	Methods []string
	// DenyMethods (constrain): methods removed.
	DenyMethods []string
	// Surcharge (constrain): replaces the fee schedule's surcharge rules (empty: no surcharge;
	// nil: absent).
	Surcharge []SurchargeSpec
	// CountrySensitive (route): the routed country decides the price, so a payer from another
	// country is flagged for review.
	CountrySensitive bool
	// MarkupBps (route or constrain): an FX spread in basis points for conversions this rule
	// causes (replaces the configured fx markup; a constraint's wins over the route's).
	MarkupBps *string
	// Tags are labels copied into the decision.
	Tags []string
}

// Markup is the markup, when set and well-formed.
func (a Action) Markup() (uint32, bool) {
	if a.MarkupBps == nil {
		return 0, false
	}
	return parseU32(*a.MarkupBps)
}

// parseU32 parses like Rust's u32 FromStr: an optional '+' and ASCII digits.
func parseU32(text string) (uint32, bool) {
	text = strings.TrimPrefix(text, "+")
	if text == "" {
		return 0, false
	}
	var out uint64
	for i := 0; i < len(text); i++ {
		c := text[i]
		if c < '0' || c > '9' {
			return 0, false
		}
		out = out*10 + uint64(c-'0')
		if out > 1<<32-1 {
			return 0, false
		}
	}
	return uint32(out), true
}

// RouteEntry is one gateway of a route.
type RouteEntry struct {
	// Gateway is the gateway (driver config name).
	Gateway string
	// Methods are the method kinds offered through it (nil: the gateway's own).
	Methods []string
	// Currency is the presentment currency.
	Currency *CurrencyChoice
	// CurrencyFallback, with currency local: what to use when the gateway doesn't take the local
	// currency.
	CurrencyFallback *string
	// Label is the display name in the picker.
	Label *string
}

// NewRouteEntry is gateway with its defaults.
func NewRouteEntry(gatewayName string) RouteEntry { return RouteEntry{Gateway: gatewayName} }

// WithMethods offers only these method kinds.
func (e RouteEntry) WithMethods(methods ...string) RouteEntry {
	e.Methods = append([]string{}, methods...)
	return e
}

// WithCurrency presents in currency (base, local, or an ISO code).
func (e RouteEntry) WithCurrency(currency string) RouteEntry {
	choice := ParseCurrencyChoice(currency)
	e.Currency = &choice
	return e
}

// WithCurrencyFallback sets, with local, the currency used when the gateway doesn't take the
// local one.
func (e RouteEntry) WithCurrencyFallback(currency string) RouteEntry {
	e.CurrencyFallback = &currency
	return e
}

// WithLabel sets the picker label.
func (e RouteEntry) WithLabel(label string) RouteEntry { e.Label = &label; return e }

// CurrencyChoice is base, local or an ISO 4217 code (upper-cased).
type CurrencyChoice string

// The symbolic currency choices.
const (
	// CurrencyBase is the intent's currency: no conversion.
	CurrencyBase CurrencyChoice = "base"
	// CurrencyLocal is the currency of the customer's country (falls back to currency_fallback).
	CurrencyLocal CurrencyChoice = "local"
)

// ParseCurrencyChoice parses base, local or a code (trimmed and upper-cased).
func ParseCurrencyChoice(text string) CurrencyChoice {
	switch text {
	case "base":
		return CurrencyBase
	case "local":
		return CurrencyLocal
	}
	return CurrencyChoice(asciiUpper(strings.TrimSpace(text)))
}

// Code is the ISO code, when the choice is one.
func (c CurrencyChoice) Code() (string, bool) {
	if c == CurrencyBase || c == CurrencyLocal {
		return "", false
	}
	return string(c), true
}

// String is the wire form.
func (c CurrencyChoice) String() string { return string(c) }

// Fallback is none or default.
type Fallback string

// The fallbacks.
const (
	// FallbackNone fails with no_gateway.
	FallbackNone Fallback = "none"
	// FallbackDefault continues with the default route.
	FallbackDefault Fallback = "default"
)

// Picker is what the picker shows for a route.
type Picker string

// The pickers.
const (
	// PickerListed shows exactly the listed gateways.
	PickerListed Picker = "listed"
	// PickerListedThenConfigured shows the listed gateways, then every other configured gateway
	// in the base currency (0.2).
	PickerListedThenConfigured Picker = "listed_then_configured"
)

// SurchargeSpec is a surcharge rule inside a constraint (amounts name their currency).
type SurchargeSpec struct {
	// Name is a name for the breakdown.
	Name *string
	// Bps is basis points of the amount.
	Bps *string
	// Fixed is a fixed amount.
	Fixed *MoneySpec
	// Min is the smallest surcharge.
	Min *MoneySpec
	// Max is the largest surcharge.
	Max *MoneySpec
	// Gateway restricts it to this gateway.
	Gateway *string
	// Method restricts it to this method kind.
	Method *string
	// Currency restricts it to this presentment currency.
	Currency *string
}

// DefaultUse is what the default route is.
type DefaultUse string

// The default routes.
const (
	// UseSettingsRoute is the owner's egypay.route setting, else EGYPAY_ROUTE, else the default
	// gateway (0.2).
	UseSettingsRoute DefaultUse = "settings_route"
	// UseGateways is an explicit list.
	UseGateways DefaultUse = "gateways"
	// UseNone is no gateway: no_gateway.
	UseNone DefaultUse = "none"
)

// DefaultRoute is the rule set's default route.
type DefaultRoute struct {
	// Use is settings_route (0.2), gateways or none.
	Use DefaultUse
	// Gateways, with use gateways.
	Gateways []RouteEntry
	// Picker is what the picker shows (nil: listed_then_configured).
	Picker *Picker
}

// NewDefaultRoute is the settings route.
func NewDefaultRoute() DefaultRoute { return DefaultRoute{Use: UseSettingsRoute} }

// ---- builder -----------------------------------------------------------------------------------

// AttrBuilder builds a leaf condition on one attribute.
type AttrBuilder struct{ attr string }

// Attr starts a leaf condition on attribute.
func Attr(attribute string) AttrBuilder { return AttrBuilder{attr: attribute} }

func (a AttrBuilder) leaf(op Op) *Leaf { return &Leaf{Attr: a.attr, Op: op} }

func (a AttrBuilder) withValues(op Op, values []string) Condition {
	l := a.leaf(op)
	l.Values = append([]string{}, values...)
	return Condition{Kind: CondLeaf, Leaf: l}
}

// Eq is equal to a string.
func (a AttrBuilder) Eq(value string) Condition {
	l := a.leaf(OpEq)
	l.Value = value
	return Condition{Kind: CondLeaf, Leaf: l}
}

// Is is equal to a boolean.
func (a AttrBuilder) Is(value bool) Condition {
	l := a.leaf(OpEq)
	l.Value = value
	return Condition{Kind: CondLeaf, Leaf: l}
}

// Ne is present and not equal.
func (a AttrBuilder) Ne(value string) Condition {
	l := a.leaf(OpNe)
	l.Value = value
	return Condition{Kind: CondLeaf, Leaf: l}
}

// OneOf is one of values.
func (a AttrBuilder) OneOf(values ...string) Condition { return a.withValues(OpIn, values) }

// NotIn is present and none of values.
func (a AttrBuilder) NotIn(values ...string) Condition { return a.withValues(OpNotIn, values) }

// Intersects is a set sharing an element with values.
func (a AttrBuilder) Intersects(values ...string) Condition {
	return a.withValues(OpIntersects, values)
}

// Between is min ≤ amount < max (either bound optional; same currency only).
func (a AttrBuilder) Between(min, max *MoneySpec) Condition {
	l := a.leaf(OpBetween)
	l.Min, l.Max = min, max
	return Condition{Kind: CondLeaf, Leaf: l}
}

// Exists has a value.
func (a AttrBuilder) Exists() Condition { return Condition{Kind: CondLeaf, Leaf: a.leaf(OpExists)} }

// Missing has no value.
func (a AttrBuilder) Missing() Condition {
	return Condition{Kind: CondLeaf, Leaf: a.leaf(OpMissing)}
}

// RuleSetBuilder builds a RuleSet in code.
type RuleSetBuilder struct {
	rules []RuleEntry
	def   *DefaultRoute
}

// NewRuleSetBuilder starts building a rule set.
func NewRuleSetBuilder() *RuleSetBuilder { return &RuleSetBuilder{} }

// Route adds a route rule.
func (b *RuleSetBuilder) Route(id string, build func(*RuleBuilder)) *RuleSetBuilder {
	return b.add(id, KindRoute, build)
}

// Constrain adds a constrain rule.
func (b *RuleSetBuilder) Constrain(id string, build func(*RuleBuilder)) *RuleSetBuilder {
	return b.add(id, KindConstrain, build)
}

func (b *RuleSetBuilder) add(id string, kind RuleKind, build func(*RuleBuilder)) *RuleSetBuilder {
	rule := NewRule(id, kind)
	if build != nil {
		build(&RuleBuilder{rule: &rule})
	}
	b.rules = append(b.rules, RuleEntry{Rule: &rule})
	return b
}

// Rule adds a rule as it is.
func (b *RuleSetBuilder) Rule(rule Rule) *RuleSetBuilder {
	b.rules = append(b.rules, RuleEntry{Rule: &rule})
	return b
}

// DefaultRoute sets the default route.
func (b *RuleSetBuilder) DefaultRoute(def DefaultRoute) *RuleSetBuilder {
	b.def = &def
	return b
}

// Build is the rule set; a config error when a rule is malformed.
func (b *RuleSetBuilder) Build() (RuleSet, error) {
	set := RuleSet{Version: "1", Rules: append([]RuleEntry{}, b.rules...), Default: b.def}
	if err := set.CheckShape(); err != nil {
		return RuleSet{}, err
	}
	return set, nil
}

// RuleBuilder builds one rule.
type RuleBuilder struct{ rule *Rule }

// Priority sets the priority (higher runs first).
func (b *RuleBuilder) Priority(priority int64) *RuleBuilder { b.rule.Priority = priority; return b }

// When sets the condition.
func (b *RuleBuilder) When(condition Condition) *RuleBuilder { b.rule.When = &condition; return b }

// Description sets the description.
func (b *RuleBuilder) Description(text string) *RuleBuilder { b.rule.Description = &text; return b }

// Locked locks the rule (central rules only).
func (b *RuleBuilder) Locked() *RuleBuilder { b.rule.Locked = true; return b }

// Gateway adds a gateway to a route.
func (b *RuleBuilder) Gateway(entry RouteEntry) *RuleBuilder {
	b.rule.Then.Gateways = append(b.rule.Then.Gateways, entry)
	return b
}

// Fallback sets the fallback of a route.
func (b *RuleBuilder) Fallback(fallback Fallback) *RuleBuilder {
	b.rule.Then.Fallback = &fallback
	return b
}

// Picker sets the picker of a route.
func (b *RuleBuilder) Picker(picker Picker) *RuleBuilder { b.rule.Then.Picker = &picker; return b }

// Currency sets the currency (route default, or forced by a constraint).
func (b *RuleBuilder) Currency(currency string) *RuleBuilder {
	choice := ParseCurrencyChoice(currency)
	b.rule.Then.Currency = &choice
	return b
}

// Deny removes gateways.
func (b *RuleBuilder) Deny(gateways ...string) *RuleBuilder {
	b.rule.Then.Deny = append([]string{}, gateways...)
	return b
}

// AllowOnly keeps only these gateways.
func (b *RuleBuilder) AllowOnly(gateways ...string) *RuleBuilder {
	b.rule.Then.AllowOnly = append([]string{}, gateways...)
	return b
}

// DenyMethods removes methods.
func (b *RuleBuilder) DenyMethods(methods ...string) *RuleBuilder {
	b.rule.Then.DenyMethods = append([]string{}, methods...)
	return b
}

// Methods allows only these methods.
func (b *RuleBuilder) Methods(methods ...string) *RuleBuilder {
	b.rule.Then.Methods = append([]string{}, methods...)
	return b
}

// MarkupBps sets an FX spread for this rule's conversions.
func (b *RuleBuilder) MarkupBps(bps uint32) *RuleBuilder {
	text := fmt.Sprint(bps)
	b.rule.Then.MarkupBps = &text
	return b
}

// CountrySensitive flags a payer from another country for review.
func (b *RuleBuilder) CountrySensitive() *RuleBuilder {
	b.rule.Then.CountrySensitive = true
	return b
}

// Tags adds tags.
func (b *RuleBuilder) Tags(tags ...string) *RuleBuilder {
	b.rule.Then.Tags = append([]string{}, tags...)
	return b
}
