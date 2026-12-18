package egypay

import (
	"context"
	"encoding/json"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/fx"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// Routing with rules: the decision taken for an intent, the exchange rates locked for it, and
// the attempts it starts.
//
// With no routing rules anywhere, nothing here runs: routing is exactly 0.2's. With rules, an
// intent's plan (which rules matched, the route, the constraints, the resolved country) is taken
// once, stored on the intent, and reused by every later call; the facts of the moment (circuits,
// credentials, rates) are applied again each time. Rates are locked per intent and currency for
// EGYPAY_FX_QUOTE_TTL seconds.

// routedColumns is what a rules-routed attempt records besides a plain one.
type routedColumns struct {
	baseAmount  *gateway.Money
	fxQuoteID   *int64
	routingRule *string
}

// fill copies the columns (and the intent) onto a new transaction; a nil receiver adds only the
// intent.
func (c *routedColumns) fill(n *store.NewTransaction, intent *store.PaymentIntent) {
	if intent != nil {
		id := intent.ID
		n.IntentID = &id
	}
	if c == nil {
		return
	}
	n.BaseAmount = c.baseAmount
	n.FxQuoteID = c.fxQuoteID
	n.RoutingRule = c.routingRule
}

type lockedQuote struct {
	currency  string
	id        int64
	reference string
}

// intentRouting is the routing state of an intent, ready to use.
type intentRouting struct {
	plan     routing.Plan
	decision routing.Decision
	quotes   []lockedQuote
}

func (r *intentRouting) quoteFor(currency string) *lockedQuote {
	for i := range r.quotes {
		if r.quotes[i].currency == currency {
			return &r.quotes[i]
		}
	}
	return nil
}

func (r *intentRouting) columns(intent *store.PaymentIntent, candidate routing.Candidate) *routedColumns {
	out := &routedColumns{routingRule: r.decision.RouteRule}
	if candidate.Currency != string(intent.Amount.Currency) {
		base := intent.Amount
		out.baseAmount = &base
		if quote := r.quoteFor(candidate.Currency); quote != nil {
			id := quote.id
			out.fxQuoteID = &id
		}
	}
	return out
}

func quoteRate(q *store.Quote) *fx.Rate {
	from, err := gateway.ParseCurrency(q.BaseCurrency)
	if err != nil {
		return nil
	}
	to, err := gateway.ParseCurrency(q.PresentmentCurrency)
	if err != nil {
		return nil
	}
	rate, err := fx.NewRate(from, to, q.Rate, q.Per)
	if err != nil {
		return nil
	}
	rate.On = q.RateDate
	rate.Provider = q.RateProvider
	return &rate
}

func specMinor(spec *routing.MoneySpec, code string) (int64, bool) {
	if spec == nil || !strings.EqualFold(spec.Currency, code) {
		return 0, false
	}
	n, err := strconv.ParseInt(spec.Minor, 10, 64)
	return n, err == nil
}

// ruleSurcharge is a surcharge from the rules for gatewayName/method ("" = none) on amount
// (presentment currency).
func ruleSurcharge(plan routing.Plan, gatewayName, method string, amount gateway.Money) int64 {
	var total int64
	code := string(amount.Currency)
	for _, spec := range plan.Surcharge {
		if (spec.Gateway != nil && *spec.Gateway != gatewayName) ||
			(spec.Method != nil && (method == "" || *spec.Method != method)) ||
			(spec.Currency != nil && !strings.EqualFold(*spec.Currency, code)) {
			continue
		}
		var part int64
		if spec.Bps != nil {
			if bps, err := strconv.ParseInt(*spec.Bps, 10, 64); err == nil {
				// Half-up on the basis points, like the fee schedule.
				part = saturatingAdd(part, (amount.Minor*bps+5_000)/10_000)
			}
		}
		if fixed, ok := specMinor(spec.Fixed, code); ok {
			part = saturatingAdd(part, fixed)
		}
		if minimum, ok := specMinor(spec.Min, code); ok {
			part = max(part, minimum)
		}
		if maximum, ok := specMinor(spec.Max, code); ok {
			part = min(part, maximum)
		}
		total = saturatingAdd(total, max(part, 0))
	}
	return total
}

func requestKinds(request *gateway.CheckoutRequest) []string {
	out := make([]string, 0, len(request.Methods))
	for _, m := range request.Methods {
		out = append(out, m.Kind())
	}
	return out
}

func scopeName(owner gateway.Owner) *string {
	name := "tenant"
	if owner.IsCentral() {
		name = "central"
	}
	return &name
}

// ruleLayers are the routing rule layers for owner from every source: the central ones, and for
// a tenant its own.
func (p *Payments) ruleLayers(ctx context.Context, owner gateway.Owner) ([]routing.RuleLayer, error) {
	sources := p.e.RulesSources()
	owners := []gateway.Owner{""}
	if !owner.IsCentral() {
		owners = append(owners, owner)
	}
	var layers []routing.RuleLayer
	for _, layerOwner := range owners {
		for _, source := range sources {
			sctx := ctx
			if source.UsesStorage() {
				sctx = p.in(ctx, layerOwner)
			}
			found, err := source.Rules(sctx, layerOwner)
			if err != nil {
				return nil, err
			}
			layers = append(layers, found...)
		}
	}
	return layers, nil
}

// RoutingRules are the merged routing rules of this scope (locked central rules, then the
// tenant's, then the rest of the central ones). With none anywhere, IsLegacy is true and routing
// is exactly 0.2's. A source's error (configured rules that don't parse) fails closed.
func (p *Payments) RoutingRules(ctx context.Context) (routing.MergedRules, error) {
	return p.mergedRules(ctx, p.Owner(ctx))
}

func (p *Payments) mergedRules(ctx context.Context, owner gateway.Owner) (routing.MergedRules, error) {
	layers, err := p.ruleLayers(ctx, owner)
	if err != nil {
		return routing.MergedRules{}, err
	}
	merged, diagnostics := routing.Merge(layers)
	for _, d := range diagnostics {
		p.e.log().WarnContext(ctx, "egypay routing rules: "+d.Message, "code", d.Code)
	}
	return merged, nil
}

// gatewayFacts is what every gateway of owner can do now.
func (p *Payments) gatewayFacts(ctx context.Context, owner gateway.Owner) (routing.GatewayFacts, error) {
	config := p.e.config
	facts := routing.GatewayFacts{
		Gateways:        map[string]routing.GatewayFact{},
		FX:              routing.FxFactsFrom(config.Routing.Fx),
		CountryCurrency: map[string]string{},
	}
	s, err := p.e.OwnerSettings(ctx, owner)
	if err != nil {
		return facts, err
	}
	switch {
	case s != nil:
		facts.SettingsRoute = s.RouteOrder().Gateways()
	case len(config.Routing.Route) == 0:
		facts.SettingsRoute = []string{config.Default}
	default:
		facts.SettingsRoute = slices.Clone(config.Routing.Route)
	}
	names := slices.Clone(facts.SettingsRoute)
	for _, name := range config.DriverNames() {
		if !slices.Contains(names, name) {
			names = append(names, name)
		}
	}
	for _, name := range names {
		driver, err := p.DriverFor(ctx, owner, name)
		if err != nil {
			continue
		}
		dc := driver.Config()
		caps := driver.Capabilities()
		allowed := dc.Methods()
		configured := dc.Currencies()
		var currencies []string
		switch {
		case caps.Currencies.Currencies == nil && len(configured) == 0:
		case caps.Currencies.Currencies == nil:
			currencies = slices.Clone(configured)
		case len(configured) == 0:
			currencies = slices.Clone(caps.Currencies.Currencies)
		default:
			currencies = []string{}
			for _, c := range caps.Currencies.Currencies {
				if slices.Contains(configured, c) {
					currencies = append(currencies, c)
				}
			}
		}
		limits := map[string]routing.Limit{}
		for currency, minimum := range caps.Currencies.Minimums {
			m := minimum
			limits[currency] = routing.NewLimit(&m, nil)
		}
		// min_minor/max_minor are in the gateway's own currency (limits_currency, else its single
		// configured currency, else EGP as in 0.2).
		minMinor, hasMin := dc.MinMinor()
		maxMinor, hasMax := dc.MaxMinor()
		if hasMin || hasMax {
			currency := "EGP"
			if v, ok := dc.Get("limits_currency"); ok && v != "" {
				currency = strings.ToUpper(v)
			} else if len(configured) == 1 {
				currency = configured[0]
			}
			var minP, maxP *int64
			if hasMin {
				minP = &minMinor
			}
			if hasMax {
				maxP = &maxMinor
			}
			limit := routing.NewLimit(minP, maxP)
			if existing, ok := limits[currency]; ok {
				limit = existing.Stricter(limit)
			}
			limits[currency] = limit
		}
		methods := []string{}
		for _, m := range caps.Methods {
			if len(allowed) == 0 || slices.Contains(allowed, m) {
				methods = append(methods, m)
			}
		}
		granularity := map[string]string{}
		for c, step := range caps.Currencies.Granularity {
			granularity[c] = strconv.FormatInt(step, 10)
		}
		label := dc.Label()
		fact := routing.GatewayFact{
			Driver:           dc.Driver,
			Configured:       len(driver.Gateway().ConfigKeys().Missing(dc)) == 0,
			Enabled:          dc.IsEnabled(),
			CircuitOpen:      !driver.CircuitClosed(ctx),
			Methods:          methods,
			Currencies:       currencies,
			MethodCurrencies: caps.Currencies.MethodCurrencies,
			Limits:           limits,
			Granularity:      granularity,
			Label:            &label,
		}
		if v, ok := dc.Get("currency"); ok && v != "" {
			upper := strings.ToUpper(v)
			fact.DefaultCurrency = &upper
		}
		facts.Gateways[name] = fact
	}
	return facts, nil
}

// routingFor is the routing of an open intent: its stored plan (taken now when it has none and
// the scope has rules), with today's facts and the rates locked for it. Nil: no rules, 0.2
// routing.
func (p *Payments) routingFor(ctx context.Context, owner gateway.Owner, intent *store.PaymentIntent, routingContext *routing.RoutingContext, methods []string) (*intentRouting, error) {
	template, err := intentTemplate(intent)
	if err != nil {
		return nil, err
	}
	contextFor := func() *routing.RoutingContext {
		var c routing.RoutingContext
		if routingContext != nil {
			c = *routingContext
		} else {
			c = *routing.ContextFromRequest(template)
		}
		c.Amount = intent.Amount
		return &c
	}
	var plan routing.Plan
	var current *routing.RoutingContext
	if intent.RoutingDecision != nil {
		if err := json.Unmarshal([]byte(*intent.RoutingDecision), &plan); err != nil {
			return nil, gateway.ErrConfig("intent %s routing: %v", intent.Reference, err)
		}
		current = contextFor()
	} else {
		rules, err := p.mergedRules(ctx, owner)
		if err != nil {
			return nil, err
		}
		if rules.IsLegacy() {
			return nil, nil
		}
		current = contextFor()
		if current.Scope == nil {
			current.Scope = scopeName(owner)
		}
		plan = routing.PlanFor(rules, current, gateway.Now(ctx), routing.EvaluateOptions{})
		if plan, err = p.storePlan(ctx, owner, intent, plan); err != nil {
			return nil, err
		}
	}
	if plan.Legacy {
		return nil, nil
	}
	if len(methods) > 0 {
		current.Methods = slices.Clone(methods)
	}
	facts, err := p.gatewayFacts(ctx, owner)
	if err != nil {
		return nil, err
	}
	quotes, err := p.lockRates(ctx, owner, intent, plan, &facts)
	if err != nil {
		return nil, err
	}
	decision := routing.Refilter(plan, current, facts)
	setQuote := func(candidates []routing.Candidate) {
		for i := range candidates {
			if candidates[i].Rate == nil {
				continue
			}
			for _, q := range quotes {
				if q.currency == candidates[i].Currency {
					reference := q.reference
					candidates[i].Quote = &reference
					break
				}
			}
		}
	}
	setQuote(decision.Candidates)
	setQuote(decision.Dropped)
	return &intentRouting{plan: plan, decision: decision, quotes: quotes}, nil
}

// storePlan stores plan on the intent unless another request stored one first (that one wins).
func (p *Payments) storePlan(ctx context.Context, owner gateway.Owner, intent *store.PaymentIntent, plan routing.Plan) (routing.Plan, error) {
	text, err := json.Marshal(plan)
	if err != nil {
		return plan, gateway.ErrConfig("intent routing: %v", err)
	}
	contextText, _ := json.Marshal(plan.Context)
	stored, err := store.StorePlan(p.in(ctx, owner), intent.ID, string(text), plan.RulesHash, plan.Country.Value, string(contextText))
	if err != nil {
		return plan, err
	}
	if stored == nil || stored.RoutingDecision == nil {
		return plan, nil
	}
	var out routing.Plan
	if err := json.Unmarshal([]byte(*stored.RoutingDecision), &out); err != nil {
		return plan, gateway.ErrConfig("intent routing: %v", err)
	}
	return out, nil
}

// lockRates locks (or reuses) a rate from the intent's currency to every currency the plan may
// present in, and puts them in facts.
func (p *Payments) lockRates(ctx context.Context, owner gateway.Owner, intent *store.PaymentIntent, plan routing.Plan, facts *routing.GatewayFacts) ([]lockedQuote, error) {
	base := intent.Amount.Currency
	wanted := plan.FixedCurrencies()
	if plan.Country.Value != nil {
		if local, ok := facts.LocalCurrency(*plan.Country.Value); ok && !slices.Contains(wanted, local) {
			wanted = append(wanted, local)
			slices.Sort(wanted)
		}
	}
	wanted = slices.DeleteFunc(wanted, func(c string) bool { return c == string(base) })
	var out []lockedQuote
	if len(wanted) == 0 {
		return out, nil
	}
	rates := p.e.Rates()
	settings := p.e.config.Routing.Fx
	sctx := p.in(ctx, owner)
	now := store.Now(ctx)
	today := now.Format(time.DateOnly)
	for _, currency := range wanted {
		to, err := gateway.ParseCurrency(currency)
		if err != nil {
			continue
		}
		latest, err := store.LatestQuote(sctx, owner.Key(), intent.ID, currency)
		if err != nil {
			return nil, err
		}
		if latest != nil && latest.ExpiresAt.After(now) {
			if rate := quoteRate(latest); rate != nil {
				facts.Rates = append(facts.Rates, *rate)
				out = append(out, lockedQuote{currency: currency, id: latest.ID, reference: latest.Reference})
				continue
			}
		}
		rate, err := rates.Rate(ctx, base, to, today)
		if err != nil {
			return nil, err
		}
		if rate == nil {
			continue
		}
		generation := int64(1)
		if latest != nil {
			generation = latest.Generation + 1
		}
		markup := settings.MarkupBps
		if plan.MarkupBps != nil {
			markup = *plan.MarkupBps
		}
		rounding := settings.Rounding
		if rounding == "" {
			rounding = fx.HalfUp
		}
		// A concurrent request may insert the same generation first: its quote wins.
		quote, err := store.InsertQuote(sctx, store.Quote{
			TenantID: owner.Key(), Reference: "fxq_" + gateway.NewReference()[4:], IntentID: intent.ID,
			Generation: generation, BaseMinor: intent.Amount.Minor, BaseCurrency: string(base),
			PresentmentCurrency: currency, Rate: rate.Rate, Per: rate.Per, RateDate: rate.On,
			RateProvider: rate.Provider, Rounding: string(rounding), MarkupBps: int64(markup),
			ExpiresAt: now.Add(time.Duration(max(settings.QuoteTTLSeconds, 60)) * time.Second),
		})
		if err != nil {
			return nil, err
		}
		if quote != nil {
			if stored := quoteRate(quote); stored != nil {
				facts.Rates = append(facts.Rates, *stored)
				out = append(out, lockedQuote{currency: currency, id: quote.ID, reference: quote.Reference})
			}
		}
	}
	return out, nil
}

// Decision is the routing decision of an intent with today's facts (with its trace); nil when
// the scope has no rules.
func (p *Payments) Decision(ctx context.Context, intentReference string) (*routing.Decision, error) {
	intent, err := p.intentOrFail(ctx, intentReference)
	if err != nil {
		return nil, err
	}
	r, err := p.routingFor(ctx, p.Owner(ctx), intent, nil, nil)
	if err != nil || r == nil {
		return nil, err
	}
	return &r.decision, nil
}

// RefreshDecision takes the intent's routing decision again with the current rules (after a
// rules change, or a new country signal). Refused while an attempt is in doubt.
func (p *Payments) RefreshDecision(ctx context.Context, intentReference string, routingContext *routing.RoutingContext) (*routing.Decision, error) {
	intent, err := p.intentOrFail(ctx, intentReference)
	if err != nil {
		return nil, err
	}
	if err := requireOpen(intent); err != nil {
		return nil, err
	}
	owner := p.Owner(ctx)
	// An attempt without a page (being created, or timed out) blocks any change.
	none := ""
	if _, err := p.reusableAttempt(ctx, owner, intent, &none, nil); err != nil {
		return nil, err
	}
	if err := store.UpdateIntent(p.in(ctx, owner), intent.ID, map[string]any{"routing_decision": nil, "rules_hash": nil}); err != nil {
		return nil, err
	}
	intent, err = p.intentOrFail(ctx, intentReference)
	if err != nil {
		return nil, err
	}
	r, err := p.routingFor(ctx, owner, intent, routingContext, nil)
	if err != nil || r == nil {
		return nil, err
	}
	return &r.decision, nil
}

// Simulate evaluates the scope's rules for routingContext without storing anything (a dry run;
// rates come from the rate source, unlocked).
func (p *Payments) Simulate(ctx context.Context, routingContext *routing.RoutingContext) (*routing.Decision, error) {
	owner := p.Owner(ctx)
	rules, err := p.mergedRules(ctx, owner)
	if err != nil {
		return nil, err
	}
	c := *routingContext
	if c.Scope == nil {
		c.Scope = scopeName(owner)
	}
	plan := routing.PlanFor(rules, &c, gateway.Now(ctx), routing.EvaluateOptions{Verbose: true})
	facts, err := p.gatewayFacts(ctx, owner)
	if err != nil {
		return nil, err
	}
	wanted := plan.FixedCurrencies()
	if plan.Country.Value != nil {
		if local, ok := facts.LocalCurrency(*plan.Country.Value); ok && !slices.Contains(wanted, local) {
			wanted = append(wanted, local)
			slices.Sort(wanted)
		}
	}
	rates := p.e.Rates()
	today := store.Now(ctx).Format(time.DateOnly)
	for _, currency := range wanted {
		to, err := gateway.ParseCurrency(currency)
		if err != nil || to == c.Amount.Currency {
			continue
		}
		rate, err := rates.Rate(ctx, c.Amount.Currency, to, today)
		if err != nil {
			return nil, err
		}
		if rate != nil {
			facts.Rates = append(facts.Rates, *rate)
		}
	}
	decision := routing.Refilter(plan, &c, facts)
	return &decision, nil
}

// findIntent is the intent with id, falling back to intent.
func (p *Payments) reloadIntent(ctx context.Context, owner gateway.Owner, intent *store.PaymentIntent) (*store.PaymentIntent, error) {
	stored, err := store.FindIntentID(p.in(ctx, owner), intent.ID)
	if err != nil {
		return nil, err
	}
	if stored == nil {
		return intent, nil
	}
	return stored, nil
}

// checkoutByRules is the rules path of a routed checkout; nil when the scope has no rules.
func (p *Payments) checkoutByRules(ctx context.Context, owner gateway.Owner, intent *store.PaymentIntent, request *gateway.CheckoutRequest, routingContext *routing.RoutingContext) (*StartedPayment, error) {
	r, err := p.routingFor(ctx, owner, intent, routingContext, requestKinds(request))
	if err != nil || r == nil {
		return nil, err
	}
	template, err := intentTemplate(intent)
	if err != nil {
		return nil, err
	}
	template.Methods = slices.Clone(request.Methods)
	var skipped []routing.SkippedGateway
	var lastErr error
	for _, candidate := range r.decision.Route() {
		attempt := cloneRequest(template)
		attempt.Reference = gateway.NewReference()
		amount := intent.Amount
		if candidate.Amount != nil {
			amount = *candidate.Amount
		}
		extra := ruleSurcharge(r.plan, candidate.Gateway, "", amount)
		attempt.Amount = gateway.NewMoney(saturatingAdd(amount.Minor, extra), amount.Currency)
		if extra > 0 {
			attempt.Metadata["egypay_surcharge_minor"] = extra
		}
		if r.decision.RouteRule != nil {
			attempt.Metadata["egypay_routing_rule"] = *r.decision.RouteRule
		}
		reference := attempt.Reference
		started, err := p.startAttempt(ctx, owner, candidate.Gateway, attempt, intent, nil, r.columns(intent, candidate))
		if err == nil {
			started.Skipped = skipped
			if started.Intent, err = p.reloadIntent(ctx, owner, intent); err != nil {
				return nil, err
			}
			return started, nil
		}
		if !allowsFailover(err) {
			return nil, err
		}
		p.e.log().WarnContext(ctx, "egypay routed past a gateway", "gateway", candidate.Gateway, "error", err)
		skip, findErr := p.skippedGateway(ctx, owner, candidate.Gateway, reference, err)
		if findErr != nil {
			return nil, findErr
		}
		skipped = append(skipped, skip)
		lastErr = err
	}
	if lastErr == nil {
		lastErr = gateway.ErrNoGateway()
	}
	return nil, lastErr
}

// executeByRules is the rules path of Execute: the chosen gateway must be in the decision.
func (p *Payments) executeByRules(ctx context.Context, owner gateway.Owner, intent *store.PaymentIntent, request *gateway.CheckoutRequest, gatewayName, method string) (*StartedPayment, error) {
	var methods []string
	if method != "" {
		methods = []string{method}
	}
	r, err := p.routingFor(ctx, owner, intent, nil, methods)
	if err != nil || r == nil {
		return nil, err
	}
	if rule, ok := r.plan.Deny[gatewayName]; ok {
		return nil, gateway.ErrNotAllowed(gatewayName, "denied by rule "+rule)
	}
	if r.plan.AllowOnly != nil && !slices.Contains(r.plan.AllowOnly, gatewayName) {
		return nil, gateway.ErrNotAllowed(gatewayName, "not in the rules' allow-list")
	}
	candidate := r.decision.Candidate(gatewayName)
	if candidate == nil {
		for _, dropped := range r.decision.Dropped {
			if dropped.Gateway == gatewayName {
				reason := ""
				if dropped.Reason != nil {
					reason = *dropped.Reason
				}
				return nil, gateway.ErrUnavailable(gatewayName, reason)
			}
		}
		return nil, gateway.ErrNotAllowed(gatewayName, "not offered for this intent")
	}
	amount := intent.Amount
	if candidate.Amount != nil {
		amount = *candidate.Amount
	}
	extra := saturatingAdd(p.e.Fees().SurchargeFor(gatewayName, amount, method).Minor,
		ruleSurcharge(r.plan, gatewayName, method, amount))
	request.Amount = gateway.NewMoney(saturatingAdd(amount.Minor, extra), amount.Currency)
	if extra > 0 {
		request.Metadata["egypay_surcharge_minor"] = extra
	}
	if r.decision.RouteRule != nil {
		request.Metadata["egypay_routing_rule"] = *r.decision.RouteRule
	}
	started, err := p.startAttempt(ctx, owner, gatewayName, request, intent, nil, r.columns(intent, *candidate))
	if err != nil {
		return nil, err
	}
	if started.Intent, err = p.reloadIntent(ctx, owner, intent); err != nil {
		return nil, err
	}
	return started, nil
}

// optionsByRules are the picker rows of the rules path; nil when the scope has no rules.
func (p *Payments) optionsByRules(ctx context.Context, owner gateway.Owner, intent *store.PaymentIntent) ([]GatewayOption, error) {
	r, err := p.routingFor(ctx, owner, intent, nil, nil)
	if err != nil || r == nil {
		return nil, err
	}
	schedule := p.e.Fees()
	options := []GatewayOption{}
	rows := append(slices.Clone(r.decision.Candidates), r.decision.Dropped...)
	for _, candidate := range rows {
		if candidate.Reason != nil && *candidate.Reason == "not_configured" {
			continue
		}
		driver, err := p.DriverFor(ctx, owner, candidate.Gateway)
		if err != nil {
			continue
		}
		config := driver.Config()
		amount := intent.Amount
		if candidate.Amount != nil {
			amount = *candidate.Amount
		}
		methods := candidate.Methods
		if len(methods) == 0 {
			methods = slices.Clone(driver.Capabilities().Methods)
		}
		for _, method := range methods {
			extra := saturatingAdd(schedule.SurchargeFor(candidate.Gateway, amount, method).Minor,
				ruleSurcharge(r.plan, candidate.Gateway, method, amount))
			total := gateway.NewMoney(saturatingAdd(amount.Minor, extra), amount.Currency)
			reason := candidate.Reason
			if reason == nil && !intent.IsOpen() {
				text := "the intent is " + intent.Status
				reason = &text
			}
			label := config.Label()
			if candidate.Label != nil {
				label = *candidate.Label
			}
			role := candidate.Role
			option := GatewayOption{
				Gateway: candidate.Gateway, Driver: config.Driver, Label: label, Logo: config.Logo(),
				Method: method, Fees: schedule.Quote(candidate.Gateway, total, method, false),
				Surcharge: gateway.NewMoney(extra, amount.Currency), Total: total,
				Available: candidate.Available && intent.IsOpen(), Reason: reason,
				Rate: candidate.Rate, Role: &role,
			}
			if amount.Currency != intent.Amount.Currency {
				base := intent.Amount
				option.BaseAmount = &base
			}
			options = append(options, option)
		}
	}
	return options, nil
}
