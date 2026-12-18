package egypay

import (
	"bytes"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net/http"
	"strings"

	"go.laravel.com/console"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
)

// ValidateRoutingRules validates the scope's merged routing rules against its live gateways;
// what merging the layers ignored (a tenant rule naming a locked central rule) is added to the
// warnings.
func (p *Payments) ValidateRoutingRules(ctx context.Context) (routing.Report, error) {
	owner := p.Owner(ctx)
	layers, err := p.ruleLayers(ctx, owner)
	if err != nil {
		return routing.Report{}, err
	}
	rules, merging := routing.Merge(layers)
	facts, err := p.gatewayFacts(ctx, owner)
	if err != nil {
		return routing.Report{}, err
	}
	report := routing.Validate(rules, facts, p.e.Rates().IsAvailable())
	report.Warnings = append(report.Warnings, merging...)
	return report, nil
}

// ValidateRuleSet validates a rule set document against the scope's live gateways.
func (p *Payments) ValidateRuleSet(ctx context.Context, document any) (routing.Report, error) {
	facts, err := p.gatewayFacts(ctx, p.Owner(ctx))
	if err != nil {
		return routing.Report{}, err
	}
	return routing.ValidateJSON(document, facts, p.e.Rates().IsAvailable()), nil
}

// PutRoutingRule validates a rule and, when it has no errors, stores it in the
// payment_routing_rules table for this scope (at position, nil: its place or last), recording
// who changed it. The report is returned either way.
func (p *Payments) PutRoutingRule(ctx context.Context, entry routing.RuleEntry, position *int64, updatedBy *string) (routing.Report, error) {
	document := map[string]any{"version": "1", "rules": []any{entry.JSONValue()}}
	report, err := p.ValidateRuleSet(ctx, gateway.ToValue(document))
	if err != nil || !report.IsOK() {
		return report, err
	}
	owner := p.Owner(ctx)
	if err := (DatabaseRules{}).Put(p.in(ctx, owner), owner, entry, position, updatedBy); err != nil {
		return report, err
	}
	return report, nil
}

// DeleteRoutingRule removes a stored rule of this scope; false when there was none.
func (p *Payments) DeleteRoutingRule(ctx context.Context, id string) (bool, error) {
	owner := p.Owner(ctx)
	return DatabaseRules{}.Delete(p.in(ctx, owner), owner, id)
}

// ExportRoutingRules is the rule set that routes exactly as the current (0.2) route does.
func (p *Payments) ExportRoutingRules(ctx context.Context) (routing.RuleSet, error) {
	facts, err := p.gatewayFacts(ctx, p.Owner(ctx))
	if err != nil {
		return routing.RuleSet{}, err
	}
	return routing.NewRuleSetBuilder().Route("current-route", func(rule *routing.RuleBuilder) {
		for _, name := range facts.SettingsRoute {
			rule.Gateway(routing.NewRouteEntry(name))
		}
		rule.Picker(routing.PickerListedThenConfigured).Description("The route before rules (exported)")
	}).Build()
}

// ---- routing admin routes ----------------------------------------------------------------------

func reportJSON(report routing.Report) map[string]any {
	errs, warnings := report.Errors, report.Warnings
	if errs == nil {
		errs = []routing.Diagnostic{}
	}
	if warnings == nil {
		warnings = []routing.Diagnostic{}
	}
	return map[string]any{"ok": report.IsOK(), "errors": errs, "warnings": warnings}
}

func adminError(w http.ResponseWriter, err error) {
	status := http.StatusInternalServerError
	if ge := gateway.AsError(err); ge != nil {
		switch ge.Code {
		case gateway.CodeNotFound:
			status = http.StatusNotFound
		case gateway.CodeInvalidRequest, gateway.CodeConfig:
			status = http.StatusUnprocessableEntity
		}
	}
	message := "request failed"
	if status != http.StatusInternalServerError {
		message = err.Error()
	}
	body, _ := json.Marshal(map[string]any{"error": message})
	respondJSON(w, status, string(body))
}

func adminJSON(w http.ResponseWriter, status int, value any) {
	body, err := json.Marshal(value)
	if err != nil {
		adminError(w, err)
		return
	}
	respondJSON(w, status, string(body))
}

func parseAdminBody(body []byte) (any, error) {
	value, err := gateway.DecodeJSON(body)
	if err != nil {
		return nil, gateway.ErrInvalidRequest("the body is not JSON: %v", err)
	}
	return value, nil
}

// serveRoutingAdmin serves /{prefix}/routing/…: simulate, validate, rules (list) and
// rules/{id} (put). Off unless EGYPAY_ROUTING_ADMIN_ROUTES; every request goes through the gate
// (none installed: 403).
func (e *Egypay) serveRoutingAdmin(w http.ResponseWriter, r *http.Request, segments []string) {
	if !e.config.Routing.AdminRoutes || len(segments) == 0 {
		jsonError(w, http.StatusNotFound, "not found")
		return
	}
	action, args := segments[0], segments[1:]
	var name, id string
	allowed := http.MethodPost
	switch {
	case action == "simulate" && len(args) <= 1:
		name = "simulate"
	case action == "validate" && len(args) <= 1:
		name = "validate"
	case action == "rules" && r.Method == http.MethodGet && len(args) <= 1:
		name, allowed = "rules.list", http.MethodGet
	case action == "rules" && r.Method == http.MethodPut && len(args) >= 1 && len(args) <= 2 && args[0] != "":
		name, allowed, id, args = "rules.put", http.MethodPut, args[0], args[1:]
	default:
		jsonError(w, http.StatusNotFound, "not found")
		return
	}
	if r.Method != allowed {
		jsonError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	tenant := ""
	if len(args) == 1 {
		tenant = args[0]
	}
	var body []byte
	if r.Body != nil {
		var err error
		if body, err = io.ReadAll(io.LimitReader(r.Body, maxBody)); err != nil {
			jsonError(w, http.StatusBadRequest, "unreadable body")
			return
		}
	}
	ctx := r.Context()
	actor := ""
	admitted := false
	if gate := e.routingAdminGate(); gate != nil {
		actor, admitted = gate(ctx, AdminRequest{Method: r.Method, Action: name, Tenant: tenant, Headers: headerMap(r.Header)})
	}
	if !admitted {
		respondJSON(w, http.StatusForbidden, `{"error":"forbidden"}`)
		return
	}
	ctx, payments, ok := e.enter(ctx, w, tenant)
	if !ok {
		return
	}
	switch name {
	case "simulate":
		value, err := parseAdminBody(body)
		if err != nil {
			adminError(w, err)
			return
		}
		routingContext, err := routing.ContextFromSpec(value)
		if err != nil {
			adminError(w, gateway.ErrInvalidRequest("%v", err))
			return
		}
		decision, err := payments.Simulate(ctx, routingContext)
		if err != nil {
			adminError(w, err)
			return
		}
		adminJSON(w, http.StatusOK, decision)
	case "validate":
		var report routing.Report
		var err error
		if len(bytes.TrimSpace(body)) == 0 {
			report, err = payments.ValidateRoutingRules(ctx)
		} else {
			var value any
			if value, err = parseAdminBody(body); err == nil {
				report, err = payments.ValidateRuleSet(ctx, value)
			}
		}
		if err != nil {
			adminError(w, err)
			return
		}
		status := http.StatusOK
		if !report.IsOK() {
			status = http.StatusUnprocessableEntity
		}
		adminJSON(w, status, reportJSON(report))
	case "rules.list":
		rules, err := payments.RoutingRules(ctx)
		if err != nil {
			adminError(w, err)
			return
		}
		adminJSON(w, http.StatusOK, rules)
	case "rules.put":
		value, err := parseAdminBody(body)
		if err != nil {
			adminError(w, err)
			return
		}
		document, ok := value.(map[string]any)
		if !ok {
			adminError(w, gateway.ErrInvalidRequest("rule `%s`: expected an object", id))
			return
		}
		var position *int64
		if raw, ok := document["position"]; ok {
			if n, ok := raw.(json.Number); ok {
				if v, err := n.Int64(); err == nil {
					position = &v
				}
			}
			delete(document, "position")
		}
		document["id"] = id
		entry, err := ruleEntryFrom(document)
		if err != nil {
			adminError(w, gateway.ErrInvalidRequest("rule `%s`: %v", id, err))
			return
		}
		report, err := payments.PutRoutingRule(ctx, entry, position, &actor)
		if err != nil {
			adminError(w, err)
			return
		}
		status := http.StatusOK
		if !report.IsOK() {
			status = http.StatusUnprocessableEntity
		}
		adminJSON(w, status, reportJSON(report))
	}
}

// ---- routing commands --------------------------------------------------------------------------

type stringList []string

func (l *stringList) String() string     { return strings.Join(*l, ",") }
func (l *stringList) Set(v string) error { *l = append(*l, v); return nil }

// SimulateRoutingCommand shows which gateways the routing rules pick for a payment, and why.
// It writes nothing.
type SimulateRoutingCommand struct {
	egypay         *Egypay
	amount         string
	currency       string
	country        string
	billingCountry string
	ipCountry      string
	groups         stringList
	channel        string
	purpose        string
	methods        stringList
	tenant         string
	json           bool
}

// Name implements laravel.Command.
func (*SimulateRoutingCommand) Name() string { return "egypay:routing:simulate" }

// Description implements laravel.Command.
func (*SimulateRoutingCommand) Description() string {
	return "Show which gateways the routing rules pick for a payment, and why"
}

// Flags implements the command's flags.
func (c *SimulateRoutingCommand) Flags(flags *flag.FlagSet) {
	flags.StringVar(&c.amount, "amount", "", "The amount in major units (`1500.00`)")
	flags.StringVar(&c.currency, "currency", "EGP", "The amount's currency")
	flags.StringVar(&c.country, "country", "", "The customer's country (ISO 3166-1 alpha-2), as an explicit signal")
	flags.StringVar(&c.billingCountry, "billing-country", "", "The billing country signal")
	flags.StringVar(&c.ipCountry, "ip-country", "", "The IP country signal")
	flags.Var(&c.groups, "group", "A customer group (repeatable)")
	flags.StringVar(&c.channel, "channel", "", "The channel (web, mobile, …)")
	flags.StringVar(&c.purpose, "purpose", "", "The purpose (course, top_up, …)")
	flags.Var(&c.methods, "method", "A method kind the customer asked for (repeatable)")
	flags.StringVar(&c.tenant, "tenant", "", "The tenant to simulate for (default: central)")
	flags.BoolVar(&c.json, "json", false, "Print the whole decision as JSON (trace included)")
}

// Run implements laravel.Command.
func (c *SimulateRoutingCommand) Run(ctx context.Context, out *console.Console) error {
	currency, err := gateway.ParseCurrency(strings.ToUpper(c.currency))
	if err != nil {
		return err
	}
	amount, err := gateway.MoneyFromDecimal(c.amount, currency)
	if err != nil {
		return err
	}
	routingContext := routing.NewContext(amount).WithMethods(c.methods...)
	set := func(target **string, value string) {
		if value != "" {
			v := value
			*target = &v
		}
	}
	set(&routingContext.CountrySignals.Explicit, c.country)
	set(&routingContext.CountrySignals.Billing, c.billingCountry)
	set(&routingContext.CountrySignals.IP, c.ipCountry)
	for _, group := range c.groups {
		routingContext.WithGroup(group)
	}
	if c.channel != "" {
		routingContext.WithChannel(c.channel)
	}
	if c.purpose != "" {
		routingContext.WithPurpose(c.purpose)
	}
	octx, payments := c.egypay.in(ctx, c.tenant)
	decision, err := payments.Simulate(octx, routingContext)
	if err != nil {
		return err
	}
	if c.json {
		text, err := json.MarshalIndent(decision, "", "  ")
		if err != nil {
			return err
		}
		out.Line(string(text))
		if decision.Error != nil {
			return console.Exit(1)
		}
		return nil
	}
	rule := "(default route)"
	if decision.RouteRule != nil {
		rule = *decision.RouteRule
	}
	hash := decision.RulesHash
	if len(hash) > 12 {
		hash = hash[:12]
	}
	country := "unknown"
	if decision.Country.Value != nil {
		country = *decision.Country.Value
	}
	out.Linef("%s: rule %s (rules %s), country %s", scopeLabel(c.tenant), rule, hash, country)
	rows := [][]string{}
	for _, candidate := range decision.Candidates {
		amount := ""
		if candidate.Amount != nil {
			amount = candidate.Amount.Decimal() + " " + string(candidate.Amount.Currency)
		}
		rows = append(rows, []string{candidate.Gateway, string(candidate.Role), amount})
	}
	out.Table([]string{"Gateway", "Role", "Amount"}, rows)
	for _, dropped := range decision.Dropped {
		reason := ""
		if dropped.Reason != nil {
			reason = *dropped.Reason
		}
		out.Warn(fmt.Sprintf("dropped %s: %s", dropped.Gateway, reason))
	}
	if decision.Error != nil {
		out.Error(*decision.Error)
		return console.Exit(1)
	}
	return nil
}

// ValidateRoutingCommand validates the routing rules against each scope's live gateways.
type ValidateRoutingCommand struct {
	egypay *Egypay
	scope  ScopeSelection
}

// Name implements laravel.Command.
func (*ValidateRoutingCommand) Name() string { return "egypay:routing:validate" }

// Description implements laravel.Command.
func (*ValidateRoutingCommand) Description() string {
	return "Validate the routing rules against each scope's live gateways"
}

// Flags implements the command's flags.
func (c *ValidateRoutingCommand) Flags(flags *flag.FlagSet) { c.scope.flags(flags) }

// Run implements laravel.Command.
func (c *ValidateRoutingCommand) Run(ctx context.Context, out *console.Console) error {
	keys, err := c.scope.Keys(ctx, c.egypay)
	if err != nil {
		return err
	}
	failures := 0
	for _, key := range keys {
		octx, payments := c.egypay.in(ctx, key)
		report, err := payments.ValidateRoutingRules(octx)
		if err != nil {
			out.Error(fmt.Sprintf("%s: %v", scopeLabel(key), err))
			failures++
			continue
		}
		describe := func(d routing.Diagnostic) string {
			rule := "-"
			if d.Rule != nil {
				rule = *d.Rule
			}
			return fmt.Sprintf("%s: %s %s: %s", scopeLabel(key), d.Code, rule, d.Message)
		}
		for _, d := range report.Errors {
			out.Error(describe(d))
		}
		for _, d := range report.Warnings {
			out.Warn(describe(d))
		}
		if report.IsOK() {
			out.Linef("%s: ok (%d warnings)", scopeLabel(key), len(report.Warnings))
		} else {
			failures++
		}
	}
	return failed(failures)
}

// ExportRoutingCommand prints the rule set that routes exactly as the current (0.2) route does.
type ExportRoutingCommand struct {
	egypay *Egypay
	tenant string
}

// Name implements laravel.Command.
func (*ExportRoutingCommand) Name() string { return "egypay:routing:export" }

// Description implements laravel.Command.
func (*ExportRoutingCommand) Description() string {
	return "Print the rule set that routes exactly as the current route does"
}

// Flags implements the command's flags.
func (c *ExportRoutingCommand) Flags(flags *flag.FlagSet) {
	flags.StringVar(&c.tenant, "tenant", "", "The tenant whose route to export (default: central)")
}

// Run implements laravel.Command.
func (c *ExportRoutingCommand) Run(ctx context.Context, out *console.Console) error {
	octx, payments := c.egypay.in(ctx, c.tenant)
	rules, err := payments.ExportRoutingRules(octx)
	if err != nil {
		return err
	}
	text, err := json.MarshalIndent(rules, "", "  ")
	if err != nil {
		return err
	}
	out.Line(string(text))
	return nil
}
