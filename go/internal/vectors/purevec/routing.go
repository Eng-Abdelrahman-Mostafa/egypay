package purevec

import (
	"context"
	"fmt"
	"sort"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/vectors"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
)

func init() {
	vectors.RegisterHandlers(vectors.Handlers{
		"routing.evaluate":        routingEvaluate,
		"routing.refilter":        routingRefilter,
		"routing.merge":           routingMerge,
		"routing.validate":        routingValidate,
		"routing.resolve_country": routingResolveCountry,
	})
}

// decode reads a vector value into T through its JSON form (rule documents keep their money
// specs as written: they don't go through the vector money encoding).
func decode[T any](value any) (T, error) {
	var out T
	err := gateway.UnmarshalJSON(gateway.MustJSON(value), &out)
	return out, err
}

// layers is input.layers, else input.rules as the one central config layer.
func layers(input map[string]any) ([]routing.RuleLayer, error) {
	if raw, ok := input["layers"]; ok {
		return decode[[]routing.RuleLayer](raw)
	}
	return decode[[]routing.RuleLayer]([]any{map[string]any{"owner": "central", "source": "config", "rules": input["rules"]}})
}

func nowOf(input map[string]any) (time.Time, error) {
	return time.Parse(time.RFC3339Nano, vectors.Str(input, "now"))
}

// summary is the decision as the vectors record it. methods appear only for gateways whose
// expected candidate has them; constraints, fallback_used, legacy and diagnostics only when the
// case pins them; dropped compares as a multiset.
func summary(decision routing.Decision, expected map[string]any, diagnostics []string) map[string]any {
	wantsMethods := map[string]bool{}
	expectedCandidates, _ := expected["candidates"].([]any)
	for _, c := range expectedCandidates {
		m, _ := c.(map[string]any)
		if _, ok := m["methods"]; ok {
			name, _ := m["gateway"].(string)
			wantsMethods[name] = true
		}
	}
	candidates := []any{}
	for _, c := range decision.Candidates {
		out := map[string]any{"gateway": c.Gateway, "role": string(c.Role), "currency": c.Currency, "amount": nil}
		if c.Amount != nil {
			out["amount"] = fmt.Sprint(c.Amount.Minor)
		}
		if wantsMethods[c.Gateway] {
			out["methods"] = c.Methods
		}
		candidates = append(candidates, out)
	}
	dropped := []any{}
	for _, c := range decision.Dropped {
		out := map[string]any{"gateway": c.Gateway, "reason": nil}
		if c.Reason != nil {
			out["reason"] = *c.Reason
		}
		dropped = append(dropped, out)
	}
	if want, ok := expected["dropped"].([]any); ok && sameMultiset(dropped, want) {
		dropped = want
	}
	got := map[string]any{
		"route_rule": decision.RouteRule,
		"error":      decision.Error,
		"candidates": candidates,
		"dropped":    dropped,
	}
	optional := map[string]any{
		"constraints":   decision.Constraints,
		"fallback_used": decision.FallbackUsed,
		"legacy":        decision.Legacy,
		"diagnostics":   diagnostics,
	}
	for key, value := range optional {
		if _, ok := expected[key]; ok {
			got[key] = value
		}
	}
	return got
}

func sameMultiset(a, b []any) bool {
	key := func(items []any) []string {
		out := make([]string, 0, len(items))
		for _, item := range items {
			out = append(out, string(gateway.MustJSON(vectors.Normalize(item))))
		}
		sort.Strings(out)
		return out
	}
	ka, kb := key(a), key(b)
	if len(ka) != len(kb) {
		return false
	}
	for i := range ka {
		if ka[i] != kb[i] {
			return false
		}
	}
	return true
}

func diagnosticCodes(list []routing.Diagnostic) []string {
	out := []string{}
	for _, d := range list {
		out = append(out, d.Code)
	}
	return out
}

func routingEvaluate(_ context.Context, c *vectors.Case) (any, error) {
	input := c.Input
	ls, err := layers(input)
	if err != nil {
		return nil, err
	}
	merged, diagnostics := routing.Merge(ls)
	rc, err := routing.ContextFromSpec(input["context"])
	if err != nil {
		return nil, err
	}
	now, err := nowOf(input)
	if err != nil {
		return nil, err
	}
	facts, err := decode[routing.GatewayFacts](input["facts"])
	if err != nil {
		return nil, err
	}
	plan := routing.PlanFor(merged, rc, now, routing.EvaluateOptions{})
	decision := routing.Refilter(plan, rc, facts)
	expected, _ := c.Expected.(map[string]any)
	return summary(decision, expected, diagnosticCodes(diagnostics)), nil
}

func routingRefilter(_ context.Context, c *vectors.Case) (any, error) {
	input := c.Input
	ls, err := layers(input)
	if err != nil {
		return nil, err
	}
	merged, _ := routing.Merge(ls)
	rc, err := routing.ContextFromSpec(input["context"])
	if err != nil {
		return nil, err
	}
	now, err := nowOf(input)
	if err != nil {
		return nil, err
	}
	snapshot := routing.PlanFor(merged, rc, now, routing.EvaluateOptions{})
	// The snapshot is stored as JSON and read back.
	var stored routing.Plan
	if err := gateway.UnmarshalJSON(gateway.MustJSON(snapshot), &stored); err != nil {
		return nil, err
	}
	expected, _ := c.Expected.(map[string]any)
	out := map[string]any{}
	for _, pair := range [][2]string{{"facts_at_snapshot", "at_snapshot"}, {"facts", "after"}} {
		facts, err := decode[routing.GatewayFacts](input[pair[0]])
		if err != nil {
			return nil, err
		}
		want, _ := expected[pair[1]].(map[string]any)
		out[pair[1]] = summary(routing.Refilter(stored, rc, facts), want, nil)
	}
	return out, nil
}

func routingMerge(_ context.Context, c *vectors.Case) (any, error) {
	ls, err := layers(c.Input)
	if err != nil {
		return nil, err
	}
	merged, diagnostics := routing.Merge(ls)
	expected, _ := c.Expected.(map[string]any)
	out := map[string]any{}
	if _, ok := expected["order"]; ok {
		order := []string{}
		for _, r := range merged.Rules {
			order = append(order, r.Rule.ID)
		}
		out["order"] = order
	}
	if want, ok := expected["gateways"].(map[string]any); ok {
		gateways := map[string]any{}
		for id := range want {
			names := []string{}
			for _, r := range merged.Rules {
				if r.Rule.ID == id {
					for _, g := range r.Rule.Then.Gateways {
						names = append(names, g.Gateway)
					}
					break
				}
			}
			gateways[id] = names
		}
		out["gateways"] = gateways
	}
	if _, ok := expected["diagnostics"]; ok {
		out["diagnostics"] = diagnosticCodes(diagnostics)
	}
	if _, ok := expected["canonical"]; ok {
		out["canonical"] = merged.CanonicalJSON()
	}
	if _, ok := expected["rules_hash"]; ok {
		out["rules_hash"] = merged.Hash()
	}
	return out, nil
}

func routingValidate(_ context.Context, c *vectors.Case) (any, error) {
	input := c.Input
	facts, err := decode[routing.GatewayFacts](input["facts"])
	if err != nil {
		return nil, err
	}
	fxAvailable, _ := input["fx_available"].(bool)
	var report routing.Report
	if document, ok := input["document"]; ok {
		report = routing.ValidateJSON(document, facts, fxAvailable)
	} else {
		ls, err := layers(input)
		if err != nil {
			return nil, err
		}
		merged, diagnostics := routing.Merge(ls)
		report = routing.Validate(merged, facts, fxAvailable)
		report.Warnings = append(report.Warnings, diagnostics...)
	}
	return map[string]any{"errors": report.ErrorCodes(), "warnings": report.WarningCodes()}, nil
}

func routingResolveCountry(_ context.Context, c *vectors.Case) (any, error) {
	input := c.Input
	spec := map[string]any{
		"amount":          map[string]any{"minor": "100", "currency": "EGP"},
		"country_signals": input["signals"],
	}
	if precedence, ok := input["precedence"]; ok {
		spec["country_precedence"] = precedence
	}
	rc, err := routing.ContextFromSpec(spec)
	if err != nil {
		return nil, err
	}
	resolution := rc.ResolveCountry()
	return map[string]any{
		"value":        resolution.Value,
		"source":       resolution.Source,
		"ip_anonymous": resolution.IPAnonymous,
	}, nil
}
