package routing

import (
	"encoding/json"
	"fmt"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// The rule model's JSON is decoded by hand from generic values so it is exactly as strict as the
// schema: unknown fields, missing required fields, null where a value is required, wrong types
// and unknown enum values are all errors. Optional fields accept null as absent.

type object struct {
	m    map[string]any
	what string
}

func asObject(value any, what string) (object, error) {
	m, ok := value.(map[string]any)
	if !ok {
		return object{}, fmt.Errorf("%s must be an object", what)
	}
	return object{m: m, what: what}, nil
}

// only rejects keys outside allowed.
func (o object) only(allowed ...string) error {
	for key := range o.m {
		known := false
		for _, a := range allowed {
			if key == a {
				known = true
				break
			}
		}
		if !known {
			return fmt.Errorf("%s: unknown field `%s`", o.what, key)
		}
	}
	return nil
}

func (o object) has(key string) bool {
	_, ok := o.m[key]
	return ok
}

// present is the value of an optional field (absent or null: false).
func (o object) present(key string) (any, bool) {
	v, ok := o.m[key]
	if !ok || v == nil {
		return nil, false
	}
	return v, true
}

func (o object) str(key string) (string, error) {
	v, ok := o.m[key]
	if !ok {
		return "", fmt.Errorf("%s: missing field `%s`", o.what, key)
	}
	s, ok := v.(string)
	if !ok {
		return "", fmt.Errorf("%s: `%s` must be a string", o.what, key)
	}
	return s, nil
}

func (o object) optStr(key string) (*string, error) {
	v, ok := o.present(key)
	if !ok {
		return nil, nil
	}
	s, ok := v.(string)
	if !ok {
		return nil, fmt.Errorf("%s: `%s` must be a string", o.what, key)
	}
	return &s, nil
}

func (o object) boolOr(key string, def bool) (bool, error) {
	v, ok := o.m[key]
	if !ok {
		return def, nil
	}
	b, ok := v.(bool)
	if !ok {
		return false, fmt.Errorf("%s: `%s` must be a boolean", o.what, key)
	}
	return b, nil
}

func stringList(v any, what string) ([]string, error) {
	items, ok := v.([]any)
	if !ok {
		return nil, fmt.Errorf("%s must be an array", what)
	}
	out := make([]string, 0, len(items))
	for _, item := range items {
		s, ok := item.(string)
		if !ok {
			return nil, fmt.Errorf("%s must hold strings", what)
		}
		out = append(out, s)
	}
	return out, nil
}

// strs is a defaulted list: absent is empty, null is an error.
func (o object) strs(key string) ([]string, error) {
	v, ok := o.m[key]
	if !ok {
		return nil, nil
	}
	return stringList(v, o.what+"."+key)
}

// optStrs is an optional list: absent or null is nil, otherwise non-nil.
func (o object) optStrs(key string) ([]string, error) {
	v, ok := o.present(key)
	if !ok {
		return nil, nil
	}
	return stringList(v, o.what+"."+key)
}

func enumOf[T ~string](o object, key string, allowed ...T) (T, error) {
	s, err := o.str(key)
	if err != nil {
		return "", err
	}
	for _, a := range allowed {
		if T(s) == a {
			return a, nil
		}
	}
	return "", fmt.Errorf("%s: unknown variant `%s` for `%s`", o.what, s, key)
}

func optEnum[T ~string](o object, key string, allowed ...T) (*T, error) {
	if _, ok := o.present(key); !ok {
		return nil, nil
	}
	v, err := enumOf(o, key, allowed...)
	if err != nil {
		return nil, err
	}
	return &v, nil
}

func decodeRuleSet(value any) (RuleSet, error) {
	o, err := asObject(value, "rule set")
	if err != nil {
		return RuleSet{}, err
	}
	if err := o.only("version", "rules", "default"); err != nil {
		return RuleSet{}, err
	}
	set := RuleSet{}
	if set.Version, err = o.str("version"); err != nil {
		return RuleSet{}, err
	}
	raw, ok := o.m["rules"]
	if !ok {
		return RuleSet{}, fmt.Errorf("rule set: missing field `rules`")
	}
	items, ok := raw.([]any)
	if !ok {
		return RuleSet{}, fmt.Errorf("rule set: `rules` must be an array")
	}
	set.Rules = make([]RuleEntry, 0, len(items))
	for _, item := range items {
		entry, err := decodeRuleEntry(item)
		if err != nil {
			return RuleSet{}, err
		}
		set.Rules = append(set.Rules, entry)
	}
	if v, ok := o.present("default"); ok {
		def, err := decodeDefaultRoute(v)
		if err != nil {
			return RuleSet{}, err
		}
		set.Default = &def
	}
	return set, nil
}

func decodeRuleEntry(value any) (RuleEntry, error) {
	m, isObject := value.(map[string]any)
	patch := isObject
	for key := range m {
		if key != "id" && key != "enabled" {
			patch = false
		}
	}
	if patch {
		o := object{m: m, what: "rule patch"}
		id, err := o.str("id")
		if err != nil {
			return RuleEntry{}, err
		}
		if !o.has("enabled") {
			return RuleEntry{}, fmt.Errorf("rule patch: missing field `enabled`")
		}
		enabled, err := o.boolOr("enabled", false)
		if err != nil {
			return RuleEntry{}, err
		}
		return RuleEntry{Patch: &RulePatch{ID: id, Enabled: enabled}}, nil
	}
	rule, err := decodeRule(value)
	if err != nil {
		return RuleEntry{}, err
	}
	return RuleEntry{Rule: &rule}, nil
}

func decodeRule(value any) (Rule, error) {
	o, err := asObject(value, "rule")
	if err != nil {
		return Rule{}, err
	}
	if err := o.only("id", "description", "kind", "priority", "enabled", "locked", "when", "then"); err != nil {
		return Rule{}, err
	}
	r := Rule{}
	if r.ID, err = o.str("id"); err != nil {
		return Rule{}, err
	}
	o.what = "rule `" + r.ID + "`"
	if r.Description, err = o.optStr("description"); err != nil {
		return Rule{}, err
	}
	if r.Kind, err = enumOf(o, "kind", KindRoute, KindConstrain); err != nil {
		return Rule{}, err
	}
	if v, ok := o.m["priority"]; ok {
		if r.Priority, err = decodeIntString(v); err != nil {
			return Rule{}, fmt.Errorf("%s: %w", o.what, err)
		}
	}
	if r.Enabled, err = o.boolOr("enabled", true); err != nil {
		return Rule{}, err
	}
	if r.Locked, err = o.boolOr("locked", false); err != nil {
		return Rule{}, err
	}
	if v, ok := o.present("when"); ok {
		c, err := decodeCondition(v)
		if err != nil {
			return Rule{}, err
		}
		r.When = &c
	}
	then, ok := o.m["then"]
	if !ok {
		return Rule{}, fmt.Errorf("%s: missing field `then`", o.what)
	}
	if r.Then, err = decodeAction(then); err != nil {
		return Rule{}, err
	}
	return r, nil
}

// decodeIntString reads an integer written as a decimal string (numbers accepted).
func decodeIntString(v any) (int64, error) {
	switch x := v.(type) {
	case string:
		n, err := strconv.ParseInt(x, 10, 64)
		if err != nil {
			return 0, fmt.Errorf("`%s` is not an integer", x)
		}
		return n, nil
	case json.Number:
		n, err := strconv.ParseInt(x.String(), 10, 64)
		if err != nil {
			return 0, fmt.Errorf("priority must be an integer")
		}
		return n, nil
	}
	return 0, fmt.Errorf("priority must be an integer string")
}

func decodeCondition(value any) (Condition, error) {
	m, ok := value.(map[string]any)
	if !ok {
		return Condition{}, fmt.Errorf("a condition must be an object")
	}
	only := func(key string) bool {
		_, has := m[key]
		return len(m) == 1 && has
	}
	switch {
	case only("all"), only("any"):
		kind, key := CondAll, "all"
		if _, has := m["any"]; has {
			kind, key = CondAny, "any"
		}
		items, ok := m[key].([]any)
		if !ok {
			return Condition{}, fmt.Errorf("`%s` must be an array of conditions", key)
		}
		children := make([]Condition, 0, len(items))
		for _, item := range items {
			child, err := decodeCondition(item)
			if err != nil {
				return Condition{}, err
			}
			children = append(children, child)
		}
		return Condition{Kind: kind, Children: children}, nil
	case only("not"):
		child, err := decodeCondition(m["not"])
		if err != nil {
			return Condition{}, err
		}
		return Condition{Kind: CondNot, Children: []Condition{child}}, nil
	}
	leaf, err := decodeLeaf(m)
	if err != nil {
		return Condition{}, err
	}
	return Condition{Kind: CondLeaf, Leaf: &leaf}, nil
}

func decodeLeaf(m map[string]any) (Leaf, error) {
	o := object{m: m, what: "condition"}
	if err := o.only("attr", "op", "value", "values", "min", "max", "days", "from", "to", "tz"); err != nil {
		return Leaf{}, err
	}
	l := Leaf{}
	var err error
	if l.Attr, err = o.str("attr"); err != nil {
		return Leaf{}, err
	}
	if l.Op, err = enumOf(o, "op", Operators...); err != nil {
		return Leaf{}, err
	}
	if v, ok := o.present("value"); ok {
		l.Value = v
	}
	if l.Values, err = o.optStrs("values"); err != nil {
		return Leaf{}, err
	}
	if l.Min, err = decodeOptMoneySpec(o, "min"); err != nil {
		return Leaf{}, err
	}
	if l.Max, err = decodeOptMoneySpec(o, "max"); err != nil {
		return Leaf{}, err
	}
	if l.Days, err = o.optStrs("days"); err != nil {
		return Leaf{}, err
	}
	if l.From, err = o.optStr("from"); err != nil {
		return Leaf{}, err
	}
	if l.To, err = o.optStr("to"); err != nil {
		return Leaf{}, err
	}
	if l.TZ, err = o.optStr("tz"); err != nil {
		return Leaf{}, err
	}
	return l, nil
}

func decodeOptMoneySpec(o object, key string) (*MoneySpec, error) {
	v, ok := o.present(key)
	if !ok {
		return nil, nil
	}
	m, err := asObject(v, o.what+"."+key)
	if err != nil {
		return nil, err
	}
	if err := m.only("minor", "currency"); err != nil {
		return nil, err
	}
	spec := MoneySpec{}
	if spec.Minor, err = m.str("minor"); err != nil {
		return nil, err
	}
	if spec.Currency, err = m.str("currency"); err != nil {
		return nil, err
	}
	return &spec, nil
}

func decodeCurrencyChoice(o object, key string) (*CurrencyChoice, error) {
	text, err := o.optStr(key)
	if err != nil || text == nil {
		return nil, err
	}
	choice := ParseCurrencyChoice(*text)
	if code, ok := choice.Code(); ok && !isAlpha3(code) {
		return nil, fmt.Errorf("`%s` is not `base`, `local` or a currency code", *text)
	}
	return &choice, nil
}

func isAlpha3(code string) bool {
	if len(code) != 3 {
		return false
	}
	for i := 0; i < 3; i++ {
		c := code[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z') {
			return false
		}
	}
	return true
}

func decodeAction(value any) (Action, error) {
	o, err := asObject(value, "then")
	if err != nil {
		return Action{}, err
	}
	if err := o.only("gateways", "fallback", "picker", "currency", "deny", "allow_only", "methods",
		"deny_methods", "surcharge", "country_sensitive", "markup_bps", "tags"); err != nil {
		return Action{}, err
	}
	a := Action{}
	if v, ok := o.m["gateways"]; ok {
		if a.Gateways, err = decodeRouteEntries(v); err != nil {
			return Action{}, err
		}
	}
	if a.Fallback, err = optEnum(o, "fallback", FallbackNone, FallbackDefault); err != nil {
		return Action{}, err
	}
	if a.Picker, err = optEnum(o, "picker", PickerListed, PickerListedThenConfigured); err != nil {
		return Action{}, err
	}
	if a.Currency, err = decodeCurrencyChoice(o, "currency"); err != nil {
		return Action{}, err
	}
	if a.Deny, err = o.strs("deny"); err != nil {
		return Action{}, err
	}
	if a.AllowOnly, err = o.strs("allow_only"); err != nil {
		return Action{}, err
	}
	if a.Methods, err = o.optStrs("methods"); err != nil {
		return Action{}, err
	}
	if a.DenyMethods, err = o.strs("deny_methods"); err != nil {
		return Action{}, err
	}
	if v, ok := o.present("surcharge"); ok {
		items, ok := v.([]any)
		if !ok {
			return Action{}, fmt.Errorf("`surcharge` must be an array")
		}
		a.Surcharge = make([]SurchargeSpec, 0, len(items))
		for _, item := range items {
			spec, err := decodeSurcharge(item)
			if err != nil {
				return Action{}, err
			}
			a.Surcharge = append(a.Surcharge, spec)
		}
	}
	if a.CountrySensitive, err = o.boolOr("country_sensitive", false); err != nil {
		return Action{}, err
	}
	if a.MarkupBps, err = o.optStr("markup_bps"); err != nil {
		return Action{}, err
	}
	if a.Tags, err = o.strs("tags"); err != nil {
		return Action{}, err
	}
	return a, nil
}

func decodeRouteEntries(v any) ([]RouteEntry, error) {
	items, ok := v.([]any)
	if !ok {
		return nil, fmt.Errorf("`gateways` must be an array")
	}
	out := make([]RouteEntry, 0, len(items))
	for _, item := range items {
		o, err := asObject(item, "route entry")
		if err != nil {
			return nil, err
		}
		if err := o.only("gateway", "methods", "currency", "currency_fallback", "label"); err != nil {
			return nil, err
		}
		e := RouteEntry{}
		if e.Gateway, err = o.str("gateway"); err != nil {
			return nil, err
		}
		if e.Methods, err = o.optStrs("methods"); err != nil {
			return nil, err
		}
		if e.Currency, err = decodeCurrencyChoice(o, "currency"); err != nil {
			return nil, err
		}
		if e.CurrencyFallback, err = o.optStr("currency_fallback"); err != nil {
			return nil, err
		}
		if e.Label, err = o.optStr("label"); err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	return out, nil
}

func decodeSurcharge(v any) (SurchargeSpec, error) {
	o, err := asObject(v, "surcharge")
	if err != nil {
		return SurchargeSpec{}, err
	}
	if err := o.only("name", "bps", "fixed", "min", "max", "gateway", "method", "currency"); err != nil {
		return SurchargeSpec{}, err
	}
	s := SurchargeSpec{}
	for key, target := range map[string]**string{"name": &s.Name, "bps": &s.Bps, "gateway": &s.Gateway,
		"method": &s.Method, "currency": &s.Currency} {
		if *target, err = o.optStr(key); err != nil {
			return SurchargeSpec{}, err
		}
	}
	for key, target := range map[string]**MoneySpec{"fixed": &s.Fixed, "min": &s.Min, "max": &s.Max} {
		if *target, err = decodeOptMoneySpec(o, key); err != nil {
			return SurchargeSpec{}, err
		}
	}
	return s, nil
}

func decodeDefaultRoute(v any) (DefaultRoute, error) {
	o, err := asObject(v, "default")
	if err != nil {
		return DefaultRoute{}, err
	}
	if err := o.only("use", "gateways", "picker"); err != nil {
		return DefaultRoute{}, err
	}
	d := NewDefaultRoute()
	if o.has("use") {
		if d.Use, err = enumOf(o, "use", UseSettingsRoute, UseGateways, UseNone); err != nil {
			return DefaultRoute{}, err
		}
	}
	if v, ok := o.m["gateways"]; ok {
		if d.Gateways, err = decodeRouteEntries(v); err != nil {
			return DefaultRoute{}, err
		}
	}
	if d.Picker, err = optEnum(o, "picker", PickerListed, PickerListedThenConfigured); err != nil {
		return DefaultRoute{}, err
	}
	return d, nil
}

// ---- encoding ----------------------------------------------------------------------------------

// JSONValue is the rule set as a generic JSON value (the shape the decoder reads: optional fields
// omitted when absent, empty lists omitted where the schema defaults them, priority as a string).
func (s RuleSet) JSONValue() map[string]any {
	rules := make([]any, 0, len(s.Rules))
	for _, entry := range s.Rules {
		rules = append(rules, entry.JSONValue())
	}
	out := map[string]any{"version": s.Version, "rules": rules}
	if s.Default != nil {
		out["default"] = s.Default.JSONValue()
	}
	return out
}

// JSONValue is the entry as a generic JSON value.
func (e RuleEntry) JSONValue() map[string]any {
	if e.Patch != nil {
		return map[string]any{"id": e.Patch.ID, "enabled": e.Patch.Enabled}
	}
	if e.Rule != nil {
		return e.Rule.JSONValue()
	}
	return map[string]any{}
}

func strList(items []string) []any {
	out := make([]any, 0, len(items))
	for _, item := range items {
		out = append(out, item)
	}
	return out
}

// JSONValue is the rule as a generic JSON value.
func (r Rule) JSONValue() map[string]any {
	out := map[string]any{
		"id":       r.ID,
		"kind":     string(r.Kind),
		"priority": strconv.FormatInt(r.Priority, 10),
		"enabled":  r.Enabled,
		"locked":   r.Locked,
		"then":     r.Then.JSONValue(),
	}
	if r.Description != nil {
		out["description"] = *r.Description
	}
	if r.When != nil {
		out["when"] = r.When.JSONValue()
	}
	return out
}

// JSONValue is the condition as a generic JSON value.
func (c Condition) JSONValue() map[string]any {
	children := func() []any {
		out := make([]any, 0, len(c.Children))
		for _, child := range c.Children {
			out = append(out, child.JSONValue())
		}
		return out
	}
	switch c.Kind {
	case CondAll:
		return map[string]any{"all": children()}
	case CondAny:
		return map[string]any{"any": children()}
	case CondNot:
		if len(c.Children) == 0 {
			return map[string]any{"not": nil}
		}
		return map[string]any{"not": c.Children[0].JSONValue()}
	}
	if c.Leaf == nil {
		return map[string]any{}
	}
	return c.Leaf.JSONValue()
}

// JSONValue is the leaf as a generic JSON value.
func (l Leaf) JSONValue() map[string]any {
	out := map[string]any{"attr": l.Attr, "op": string(l.Op)}
	if l.Value != nil {
		out["value"] = l.Value
	}
	if l.Values != nil {
		out["values"] = strList(l.Values)
	}
	if l.Min != nil {
		out["min"] = l.Min.JSONValue()
	}
	if l.Max != nil {
		out["max"] = l.Max.JSONValue()
	}
	if l.Days != nil {
		out["days"] = strList(l.Days)
	}
	for key, value := range map[string]*string{"from": l.From, "to": l.To, "tz": l.TZ} {
		if value != nil {
			out[key] = *value
		}
	}
	return out
}

// JSONValue is the amount as a generic JSON value.
func (m MoneySpec) JSONValue() map[string]any {
	return map[string]any{"minor": m.Minor, "currency": m.Currency}
}

// JSONValue is the action as a generic JSON value.
func (a Action) JSONValue() map[string]any {
	out := map[string]any{}
	if len(a.Gateways) > 0 {
		out["gateways"] = entriesValue(a.Gateways)
	}
	if a.Fallback != nil {
		out["fallback"] = string(*a.Fallback)
	}
	if a.Picker != nil {
		out["picker"] = string(*a.Picker)
	}
	if a.Currency != nil {
		out["currency"] = string(*a.Currency)
	}
	for key, list := range map[string][]string{"deny": a.Deny, "allow_only": a.AllowOnly,
		"deny_methods": a.DenyMethods, "tags": a.Tags} {
		if len(list) > 0 {
			out[key] = strList(list)
		}
	}
	if a.Methods != nil {
		out["methods"] = strList(a.Methods)
	}
	if a.Surcharge != nil {
		items := make([]any, 0, len(a.Surcharge))
		for _, s := range a.Surcharge {
			items = append(items, s.JSONValue())
		}
		out["surcharge"] = items
	}
	if a.CountrySensitive {
		out["country_sensitive"] = true
	}
	if a.MarkupBps != nil {
		out["markup_bps"] = *a.MarkupBps
	}
	return out
}

func entriesValue(entries []RouteEntry) []any {
	out := make([]any, 0, len(entries))
	for _, e := range entries {
		out = append(out, e.JSONValue())
	}
	return out
}

// JSONValue is the route entry as a generic JSON value.
func (e RouteEntry) JSONValue() map[string]any {
	out := map[string]any{"gateway": e.Gateway}
	if e.Methods != nil {
		out["methods"] = strList(e.Methods)
	}
	if e.Currency != nil {
		out["currency"] = string(*e.Currency)
	}
	if e.CurrencyFallback != nil {
		out["currency_fallback"] = *e.CurrencyFallback
	}
	if e.Label != nil {
		out["label"] = *e.Label
	}
	return out
}

// JSONValue is the surcharge as a generic JSON value.
func (s SurchargeSpec) JSONValue() map[string]any {
	out := map[string]any{}
	for key, value := range map[string]*string{"name": s.Name, "bps": s.Bps, "gateway": s.Gateway,
		"method": s.Method, "currency": s.Currency} {
		if value != nil {
			out[key] = *value
		}
	}
	for key, value := range map[string]*MoneySpec{"fixed": s.Fixed, "min": s.Min, "max": s.Max} {
		if value != nil {
			out[key] = value.JSONValue()
		}
	}
	return out
}

// JSONValue is the default route as a generic JSON value.
func (d DefaultRoute) JSONValue() map[string]any {
	out := map[string]any{"use": string(d.Use)}
	if len(d.Gateways) > 0 {
		out["gateways"] = entriesValue(d.Gateways)
	}
	if d.Picker != nil {
		out["picker"] = string(*d.Picker)
	}
	return out
}

// ---- encoding/json -----------------------------------------------------------------------------

func unmarshalWith[T any](data []byte, decode func(any) (T, error)) (T, error) {
	value, err := gateway.DecodeJSON(data)
	if err != nil {
		var zero T
		return zero, err
	}
	return decode(value)
}

// MarshalJSON writes the rule set document.
func (s RuleSet) MarshalJSON() ([]byte, error) { return gateway.MustJSON(s.JSONValue()), nil }

// UnmarshalJSON reads a rule set strictly (without the shape checks; see CheckShape).
func (s *RuleSet) UnmarshalJSON(data []byte) (err error) {
	*s, err = unmarshalWith(data, decodeRuleSet)
	return err
}

// MarshalJSON writes the entry.
func (e RuleEntry) MarshalJSON() ([]byte, error) { return gateway.MustJSON(e.JSONValue()), nil }

// UnmarshalJSON reads a rule or a patch.
func (e *RuleEntry) UnmarshalJSON(data []byte) (err error) {
	*e, err = unmarshalWith(data, decodeRuleEntry)
	return err
}

// MarshalJSON writes the rule.
func (r Rule) MarshalJSON() ([]byte, error) { return gateway.MustJSON(r.JSONValue()), nil }

// UnmarshalJSON reads a rule strictly.
func (r *Rule) UnmarshalJSON(data []byte) (err error) {
	*r, err = unmarshalWith(data, decodeRule)
	return err
}

// MarshalJSON writes the condition.
func (c Condition) MarshalJSON() ([]byte, error) { return gateway.MustJSON(c.JSONValue()), nil }

// UnmarshalJSON reads a condition strictly.
func (c *Condition) UnmarshalJSON(data []byte) (err error) {
	*c, err = unmarshalWith(data, decodeCondition)
	return err
}

// MarshalJSON writes the action.
func (a Action) MarshalJSON() ([]byte, error) { return gateway.MustJSON(a.JSONValue()), nil }

// UnmarshalJSON reads an action strictly.
func (a *Action) UnmarshalJSON(data []byte) (err error) {
	*a, err = unmarshalWith(data, decodeAction)
	return err
}

// UnmarshalJSON reads a patch strictly ({"id", "enabled"}, both required).
func (p *RulePatch) UnmarshalJSON(data []byte) error {
	entry, err := unmarshalWith(data, decodeRuleEntry)
	if err != nil {
		return err
	}
	if entry.Patch == nil {
		return fmt.Errorf("rule patch: only `id` and `enabled` are allowed")
	}
	*p = *entry.Patch
	return nil
}

// MarshalJSON writes the leaf.
func (l Leaf) MarshalJSON() ([]byte, error) { return gateway.MustJSON(l.JSONValue()), nil }

// UnmarshalJSON reads a leaf condition strictly.
func (l *Leaf) UnmarshalJSON(data []byte) error {
	value, err := gateway.DecodeJSON(data)
	if err != nil {
		return err
	}
	m, ok := value.(map[string]any)
	if !ok {
		return fmt.Errorf("condition: expected an object")
	}
	*l, err = decodeLeaf(m)
	return err
}

// MarshalJSON writes the route entry.
func (e RouteEntry) MarshalJSON() ([]byte, error) { return gateway.MustJSON(e.JSONValue()), nil }

// UnmarshalJSON reads a route entry strictly.
func (e *RouteEntry) UnmarshalJSON(data []byte) error {
	value, err := gateway.DecodeJSON(data)
	if err != nil {
		return err
	}
	entries, err := decodeRouteEntries([]any{value})
	if err != nil {
		return err
	}
	*e = entries[0]
	return nil
}

// MarshalJSON writes the amount.
func (m MoneySpec) MarshalJSON() ([]byte, error) { return gateway.MustJSON(m.JSONValue()), nil }

// UnmarshalJSON reads an amount strictly ({"minor", "currency"}, both strings).
func (m *MoneySpec) UnmarshalJSON(data []byte) error {
	value, err := gateway.DecodeJSON(data)
	if err != nil {
		return err
	}
	spec, err := decodeOptMoneySpec(object{m: map[string]any{"amount": value}, what: "money"}, "amount")
	if err != nil {
		return err
	}
	if spec == nil {
		return fmt.Errorf("money: expected an object")
	}
	*m = *spec
	return nil
}

// MarshalJSON writes the surcharge.
func (s SurchargeSpec) MarshalJSON() ([]byte, error) { return gateway.MustJSON(s.JSONValue()), nil }

// UnmarshalJSON reads a surcharge strictly.
func (s *SurchargeSpec) UnmarshalJSON(data []byte) (err error) {
	*s, err = unmarshalWith(data, decodeSurcharge)
	return err
}

// MarshalJSON writes the default route.
func (d DefaultRoute) MarshalJSON() ([]byte, error) { return gateway.MustJSON(d.JSONValue()), nil }

// UnmarshalJSON reads a default route strictly.
func (d *DefaultRoute) UnmarshalJSON(data []byte) (err error) {
	*d, err = unmarshalWith(data, decodeDefaultRoute)
	return err
}

// ---- canonical JSON ----------------------------------------------------------------------------

// Canonical is the canonical JSON text of a generic value: object keys sorted by their UTF-8
// bytes, no whitespace, numbers written as strings.
func Canonical(value any) string {
	var b strings.Builder
	writeCanonical(&b, gateway.ToValue(value))
	return b.String()
}

func writeCanonical(b *strings.Builder, value any) {
	switch v := value.(type) {
	case nil:
		b.WriteString("null")
	case bool:
		if v {
			b.WriteString("true")
		} else {
			b.WriteString("false")
		}
	case json.Number:
		writeString(b, v.String())
	case string:
		writeString(b, v)
	case []any:
		b.WriteByte('[')
		for i, item := range v {
			if i > 0 {
				b.WriteByte(',')
			}
			writeCanonical(b, item)
		}
		b.WriteByte(']')
	case map[string]any:
		keys := make([]string, 0, len(v))
		for k := range v {
			keys = append(keys, k)
		}
		sortStrings(keys)
		b.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				b.WriteByte(',')
			}
			writeString(b, k)
			b.WriteByte(':')
			writeCanonical(b, v[k])
		}
		b.WriteByte('}')
	default:
		writeString(b, fmt.Sprint(v))
	}
}

// writeString escapes like serde_json: quote, backslash and control characters only.
func writeString(b *strings.Builder, s string) {
	const hex = "0123456789abcdef"
	b.WriteByte('"')
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch c {
		case '"':
			b.WriteString(`\"`)
		case '\\':
			b.WriteString(`\\`)
		case '\b':
			b.WriteString(`\b`)
		case '\f':
			b.WriteString(`\f`)
		case '\n':
			b.WriteString(`\n`)
		case '\r':
			b.WriteString(`\r`)
		case '\t':
			b.WriteString(`\t`)
		default:
			if c < 0x20 {
				b.WriteString(`\u00`)
				b.WriteByte(hex[c>>4])
				b.WriteByte(hex[c&0xf])
			} else {
				b.WriteByte(c)
			}
		}
	}
	b.WriteByte('"')
}
