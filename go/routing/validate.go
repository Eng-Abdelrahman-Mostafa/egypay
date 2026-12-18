package routing

import (
	"fmt"
	"strconv"
	"strings"
)

// Rule validation: the error and warning codes shared with the other ports.
//
//	errors:   schema, duplicate_id, unknown_attribute, unknown_operator, bad_operand,
//	          post_hoc_attribute, invalid_country, invalid_currency, invalid_timezone, range_empty,
//	          unknown_gateway, currency_unsupported, method_unsupported, fx_unavailable,
//	          fixed_fee_without_currency, empty_route
//	warnings: gateway_not_configured, unreachable_rule, conflicting_currency,
//	          locked_override_ignored, not_operator_on_missing, no_catch_all

// Report holds validation results.
type Report struct {
	// Errors are problems that make the rules unusable.
	Errors []Diagnostic `json:"errors"`
	// Warnings are things that are probably not what was meant.
	Warnings []Diagnostic `json:"warnings"`
}

// IsOK reports no errors.
func (r *Report) IsOK() bool { return len(r.Errors) == 0 }

// ErrorCodes are the error codes, sorted and unique.
func (r *Report) ErrorCodes() []string { return codes(r.Errors) }

// WarningCodes are the warning codes, sorted and unique.
func (r *Report) WarningCodes() []string { return codes(r.Warnings) }

func (r *Report) addError(code, rule, message string) {
	r.Errors = append(r.Errors, newDiagnostic(code, rule, message))
}

func (r *Report) addWarning(code, rule, message string) {
	r.Warnings = append(r.Warnings, newDiagnostic(code, rule, message))
}

func codes(list []Diagnostic) []string {
	out := make([]string, 0, len(list))
	for _, d := range list {
		out = append(out, d.Code)
	}
	return sortedSet(out)
}

// ValidateJSON validates a rule-set document as a generic JSON value (what an admin form or a
// config file holds): the shape first, then everything Validate checks.
func ValidateJSON(value any, facts GatewayFacts, fxAvailable bool) Report {
	report := Report{Errors: []Diagnostic{}, Warnings: []Diagnostic{}}
	// Codes a typed parse would fold into schema.
	if document, ok := value.(map[string]any); ok {
		if rules, ok := document["rules"].([]any); ok {
			ids := map[string]bool{}
			for _, rule := range rules {
				m, _ := rule.(map[string]any)
				id, _ := m["id"].(string)
				if id != "" {
					if ids[id] {
						report.addError("duplicate_id", id, fmt.Sprintf("rule id `%s` appears twice", id))
					}
					ids[id] = true
				}
				if when, ok := m["when"]; ok {
					scanOperators(when, id, &report)
				}
			}
		}
	}
	if len(report.Errors) > 0 {
		return report
	}
	set, err := decodeRuleSet(value)
	switch {
	case err != nil:
		report.addError("schema", "", fmt.Sprintf("invalid routing rules: %v", err))
	case set.Version != "1":
		report.addError("schema", "", fmt.Sprintf("version `%s` is not supported (expected \"1\")", set.Version))
	default:
		rest := Validate(Single(set), facts, fxAvailable)
		report.Errors = append(report.Errors, rest.Errors...)
		report.Warnings = append(report.Warnings, rest.Warnings...)
	}
	return report
}

func scanOperators(condition any, rule string, report *Report) {
	m, ok := condition.(map[string]any)
	if !ok {
		return
	}
	for _, key := range []string{"all", "any"} {
		if children, ok := m[key].([]any); ok {
			for _, child := range children {
				scanOperators(child, rule, report)
			}
		}
	}
	if child, ok := m["not"]; ok {
		scanOperators(child, rule, report)
	}
	if op, ok := m["op"].(string); ok && !Op(op).valid() {
		report.addError("unknown_operator", rule, fmt.Sprintf("unknown operator `%s`", op))
	}
}

// Validate validates merged rules against the owner's gateways. fxAvailable: a rate source is
// registered (conversions are possible).
func Validate(rules MergedRules, facts GatewayFacts, fxAvailable bool) Report {
	report := Report{Errors: []Diagnostic{}, Warnings: []Diagnostic{}}
	routeCatchAll := ""
	type forced struct{ currency, rule string }
	var forcedCurrencies []forced
	hasCatchAll := false
	for _, merged := range rules.Rules {
		rule := merged.Rule
		if err := rule.CheckShape(); err != nil {
			code := "bad_operand"
			if rule.Kind == KindRoute && len(rule.Then.Gateways) == 0 {
				code = "empty_route"
			}
			report.addError(code, rule.ID, err.Error())
		}
		if rule.When != nil {
			checkCondition(*rule.When, rule, &report)
		}
		checkAction(rule, facts, fxAvailable, &report)
		if !rule.Enabled {
			continue
		}
		switch rule.Kind {
		case KindRoute:
			if routeCatchAll != "" {
				report.addWarning("unreachable_rule", rule.ID, fmt.Sprintf(
					"route rule `%s` never runs: `%s` matches everything before it", rule.ID, routeCatchAll))
			}
			if isCatchAll(rule.When) {
				hasCatchAll = true
				if routeCatchAll == "" {
					routeCatchAll = rule.ID
				}
			}
		case KindConstrain:
			if rule.Then.Currency != nil {
				forcedCurrencies = append(forcedCurrencies, forced{string(*rule.Then.Currency), rule.ID})
			}
		}
	}
	distinct := map[string]bool{}
	for _, f := range forcedCurrencies {
		distinct[f.currency] = true
	}
	if len(distinct) > 1 {
		for _, f := range forcedCurrencies {
			report.addWarning("conflicting_currency", f.rule,
				"constraints force different currencies; the first matching one wins")
		}
	}
	if rules.Default.Use == UseNone && !hasCatchAll {
		report.addWarning("no_catch_all", "",
			"the default is `none` and no route rule matches everything: some checkouts get no gateway")
	}
	for _, entry := range rules.Default.Gateways {
		checkEntry("default", entry, nil, facts, fxAvailable, &report)
	}
	return report
}

func isCatchAll(when *Condition) bool {
	if when == nil {
		return true
	}
	switch when.Kind {
	case CondLeaf:
		return when.Leaf != nil && when.Leaf.Op == OpAny
	case CondAll:
		for i := range when.Children {
			if !isCatchAll(&when.Children[i]) {
				return false
			}
		}
		return true
	}
	return false
}

// alwaysPresent: attributes that always have a value.
func alwaysPresent(attribute string) bool {
	switch attribute {
	case "currency", "amount", "now", "ip.anonymous":
		return true
	}
	return false
}

func checkCondition(condition Condition, rule Rule, report *Report) {
	switch condition.Kind {
	case CondAll, CondAny:
		for _, child := range condition.Children {
			checkCondition(child, rule, report)
		}
	case CondNot:
		if len(condition.Children) == 0 {
			return
		}
		child := condition.Children[0]
		if child.Kind == CondLeaf && child.Leaf != nil && !alwaysPresent(child.Leaf.Attr) {
			switch child.Leaf.Op {
			case OpExists, OpMissing, OpAny:
			default:
				report.addWarning("not_operator_on_missing", rule.ID, fmt.Sprintf(
					"`not` around `%s` is also true when `%s` is missing; `not_in`/`ne` are false then",
					child.Leaf.Op, child.Leaf.Attr))
			}
		}
		checkCondition(child, rule, report)
	case CondLeaf:
		if condition.Leaf != nil {
			checkLeaf(*condition.Leaf, rule, report)
		}
	}
}

func isHHMM(text *string) bool {
	if text == nil {
		return true
	}
	t := *text
	if len(t) != 5 || t[2] != ':' {
		return false
	}
	h, err1 := strconv.ParseUint(strings.TrimPrefix(t[:2], "+"), 10, 8)
	m, err2 := strconv.ParseUint(strings.TrimPrefix(t[3:], "+"), 10, 8)
	return err1 == nil && err2 == nil && h <= 24 && m < 60 && (t[:2] != "24" || t[3:] == "00")
}

func checkLeaf(leaf Leaf, rule Rule, report *Report) {
	id := rule.ID
	if contains(PostHocAttributes, leaf.Attr) {
		report.addError("post_hoc_attribute", id, fmt.Sprintf("`%s` is known only after the payment; it can't route", leaf.Attr))
		return
	}
	if !IsAttribute(leaf.Attr) {
		report.addError("unknown_attribute", id, fmt.Sprintf("unknown attribute `%s`", leaf.Attr))
		return
	}
	setAttribute := leaf.Attr == "customer.groups" || leaf.Attr == "methods"
	bad := func(what string) { report.addError("bad_operand", id, what) }
	switch leaf.Op {
	case OpEq, OpNe:
		if setAttribute {
			bad(fmt.Sprintf("`%s` is a set: use intersects / contains_all", leaf.Attr))
		}
	case OpIntersects, OpDisjoint, OpContainsAll:
		if !setAttribute {
			bad(fmt.Sprintf("`%s` on `%s` (not a set)", leaf.Op, leaf.Attr))
		}
	case OpBetween:
		if leaf.Attr != "amount" {
			bad("`between` applies only to `amount`")
		}
	case OpTime:
		if leaf.TZ != nil && !IsTimeZone(*leaf.TZ) {
			report.addError("invalid_timezone", id, fmt.Sprintf("unknown time zone `%s`", *leaf.TZ))
		}
		daysOK := true
		for _, day := range leaf.Days {
			if !contains(weekdayNames[:], day) {
				daysOK = false
			}
		}
		if !daysOK || !isHHMM(leaf.From) || !isHHMM(leaf.To) {
			bad("`time` needs days mon…sun and HH:MM bounds")
		}
	}
	operands := append([]string{}, leaf.Values...)
	if s, ok := leaf.Value.(string); ok {
		operands = append(operands, s)
	}
	if isCountryAttribute(leaf.Attr) {
		for _, value := range operands {
			if _, ok := NormalizeCountry(value); !ok {
				report.addError("invalid_country", id, fmt.Sprintf("`%s` is not an ISO 3166-1 alpha-2 code", value))
			}
		}
	}
	if leaf.Attr == "currency" {
		for _, value := range operands {
			if !isCurrency(value) {
				report.addError("invalid_currency", id, fmt.Sprintf("`%s` is not an ISO 4217 code", value))
			}
		}
	}
	if leaf.Op == OpBetween {
		currencies := map[string]bool{}
		var bounds []int64
		for _, bound := range []*MoneySpec{leaf.Min, leaf.Max} {
			if bound == nil {
				continue
			}
			if !isCurrency(bound.Currency) {
				report.addError("invalid_currency", id, fmt.Sprintf("`%s` is not an ISO 4217 code", bound.Currency))
			}
			currencies[asciiUpper(strings.TrimSpace(bound.Currency))] = true
			if minor, ok := bound.MinorUnits(); ok {
				bounds = append(bounds, minor)
			} else {
				bad(fmt.Sprintf("`%s` is not minor units", bound.Minor))
			}
		}
		empty := len(currencies) > 1 ||
			(leaf.Min != nil && leaf.Max != nil && len(bounds) == 2 && bounds[0] >= bounds[1])
		if empty {
			report.addError("range_empty", id, "`between` with min ≥ max, or bounds in different currencies")
		}
	}
}

func isCurrency(code string) bool { return isAlpha3(strings.TrimSpace(code)) }

func checkAction(rule Rule, facts GatewayFacts, fxAvailable bool, report *Report) {
	then := rule.Then
	for _, name := range append(append([]string{}, then.Deny...), then.AllowOnly...) {
		if _, ok := facts.Gateways[name]; !ok {
			report.addError("unknown_gateway", rule.ID, fmt.Sprintf("unknown gateway `%s`", name))
		}
	}
	if then.Currency != nil {
		checkChoice(rule.ID, *then.Currency, nil, fxAvailable, report)
	}
	for _, entry := range then.Gateways {
		checkEntry(rule.ID, entry, then.Currency, facts, fxAvailable, report)
	}
	if then.MarkupBps != nil {
		if _, ok := then.Markup(); !ok {
			report.addError("bad_operand", rule.ID, "`markup_bps` must be a non-negative integer string")
		}
	}
	for _, surcharge := range then.Surcharge {
		if surcharge.Fixed != nil && !isCurrency(surcharge.Fixed.Currency) {
			report.addError("fixed_fee_without_currency", rule.ID, "a fixed surcharge must name its currency")
		}
	}
}

func checkChoice(rule string, choice CurrencyChoice, fact *GatewayFact, fxAvailable bool, report *Report) {
	switch choice {
	case CurrencyBase:
	case CurrencyLocal:
		if !fxAvailable {
			report.addError("fx_unavailable", rule,
				"`currency: local` converts, but no exchange-rate source is registered")
		}
	default:
		code := string(choice)
		if !isCurrency(code) {
			report.addError("invalid_currency", rule, fmt.Sprintf("`%s` is not an ISO 4217 code", code))
			return
		}
		if !fxAvailable {
			report.addError("fx_unavailable", rule, fmt.Sprintf(
				"presenting in %s converts, but no exchange-rate source is registered", code))
		}
		if fact != nil && !fact.Takes(code) {
			report.addError("currency_unsupported", rule, fmt.Sprintf("the gateway doesn't take %s", code))
		}
	}
}

func checkEntry(rule string, entry RouteEntry, routeCurrency *CurrencyChoice, facts GatewayFacts, fxAvailable bool, report *Report) {
	fact, ok := facts.Gateways[entry.Gateway]
	if !ok {
		report.addError("unknown_gateway", rule, fmt.Sprintf("unknown gateway `%s`", entry.Gateway))
		return
	}
	if !fact.Configured {
		report.addWarning("gateway_not_configured", rule, fmt.Sprintf("`%s` has no credentials for this owner", entry.Gateway))
	}
	choice := entry.Currency
	if choice == nil {
		choice = routeCurrency
	}
	if choice != nil {
		if entry.Currency != nil {
			checkChoice(rule, *entry.Currency, &fact, fxAvailable, report)
		} else if code, isCode := choice.Code(); isCode && !fact.Takes(code) {
			report.addError("currency_unsupported", rule, fmt.Sprintf("`%s` doesn't take %s", entry.Gateway, code))
		}
	}
	if entry.CurrencyFallback != nil {
		checkChoice(rule, CurrencyChoice(asciiUpper(*entry.CurrencyFallback)), &fact, fxAvailable, report)
	}
	fixed := ""
	if choice != nil {
		fixed, _ = choice.Code()
	}
	for _, method := range entry.Methods {
		method = asciiLower(method)
		offered := len(fact.Methods) == 0
		for _, m := range fact.Methods {
			if asciiEqualFold(m, method) {
				offered = true
			}
		}
		if !offered {
			report.addError("method_unsupported", rule, fmt.Sprintf("`%s` doesn't offer `%s`", entry.Gateway, method))
			continue
		}
		if list, ok := fact.MethodCurrencies[method]; ok && fixed != "" {
			found := false
			for _, c := range list {
				if asciiEqualFold(c, fixed) {
					found = true
				}
			}
			if !found {
				report.addError("method_unsupported", rule, fmt.Sprintf("`%s` on `%s` isn't available in %s", method, entry.Gateway, fixed))
			}
		}
	}
}
