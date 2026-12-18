package egypay

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"slices"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/fees"
	"github.com/eng-abdelrahman-mostafa/egypay/go/fx"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// Payment intents: what is to be paid, before (and across) gateways.
//
// Three ways to collect one intent:
//
//   - Routed: CheckoutRouted tries the route's gateways in order, failing over only when the
//     provider certainly holds nothing (see package routing).
//   - Picker: CreateIntent, then Options lists every gateway × method that can take it (label,
//     logo, surcharge, fees, limits) for the customer to choose, then Execute runs the choice.
//   - Two-step: the same calls, from a payment page that offers wallets, reference codes, cards
//     and the rest after the order exists.
//
// Every attempt is a payment of its own (its own reference, pinned to its gateway, settled only by
// that gateway's verified callbacks or inquiries). The first paid attempt pays the intent; a later
// paid attempt is flagged needs_review (the customer paid twice).

// Selection is the customer's choice in the picker: a gateway, optionally a method, and options
// for the attempt.
type Selection struct {
	Gateway string
	Method  *gateway.Method
	Options map[string]any
}

// NewSelection chooses gateway.
func NewSelection(gatewayName string) Selection {
	return Selection{Gateway: gatewayName, Options: map[string]any{}}
}

// WithMethod chooses a method.
func (s Selection) WithMethod(method gateway.Method) Selection { s.Method = &method; return s }

// WithOption adds an option for the attempt.
func (s Selection) WithOption(key string, value any) Selection {
	options := make(map[string]any, len(s.Options)+1)
	for k, v := range s.Options {
		options[k] = v
	}
	options[key] = value
	s.Options = options
	return s
}

// GatewayOption is one gateway × method the picker offers for an intent.
type GatewayOption struct {
	Gateway string `json:"gateway"`
	Driver  string `json:"driver"`
	Label   string `json:"label"`
	Logo    string `json:"logo"`
	// Method is the method kind.
	Method string `json:"method"`
	// Total is what the customer pays (the amount plus the surcharge).
	Total gateway.Money `json:"total"`
	// Surcharge is what is added for this gateway and method.
	Surcharge gateway.Money `json:"surcharge"`
	// Fees are the fees on the total.
	Fees fees.Breakdown `json:"fees"`
	// Min and Max are the gateway's configured limits.
	Min *gateway.Money `json:"min"`
	Max *gateway.Money `json:"max"`
	// Available is whether it can be chosen now; Reason says why not.
	Available bool    `json:"available"`
	Reason    *string `json:"reason"`
	// ProviderMethod is the provider's own method, when it lists them.
	ProviderMethod *gateway.Method `json:"provider_method"`
	// ProviderCharge is what the provider collects on top of the amount.
	ProviderCharge *gateway.Money `json:"provider_charge"`
	// ProviderLabel is the provider's label for the method.
	ProviderLabel *string `json:"provider_label"`
	// BaseAmount is the intent's amount when the total is in another currency.
	BaseAmount *gateway.Money `json:"base_amount,omitempty"`
	// Rate is the exchange rate used.
	Rate *fx.Rate `json:"rate,omitempty"`
	// Role is route or picker_only (rules routing only).
	Role *routing.Role `json:"role,omitempty"`
}

func intentFingerprint(request *gateway.CheckoutRequest) string {
	sum := sha256.Sum256(fmt.Appendf(nil, "intent|%d|%s", request.Amount.Minor, request.Amount.Currency))
	return hex.EncodeToString(sum[:])
}

func allowsFailover(err error) bool {
	ge := gateway.AsError(err)
	return ge != nil && ge.AllowsFailover()
}

func methodKind(method *gateway.Method) string {
	if method == nil {
		return "default"
	}
	return method.Kind()
}

// CreateIntent creates an intent for request (its amount, currency, customer, items,
// description, metadata and options become every attempt's). With an idempotency key, the same
// key returns the same intent (a different amount or currency is idempotency_conflict).
func (p *Payments) CreateIntent(ctx context.Context, request *gateway.CheckoutRequest) (*store.PaymentIntent, error) {
	return p.openIntent(ctx, p.Owner(ctx), request)
}

func (p *Payments) openIntent(ctx context.Context, owner gateway.Owner, request *gateway.CheckoutRequest) (*store.PaymentIntent, error) {
	if err := request.Validate(); err != nil {
		return nil, err
	}
	tenant := owner.Key()
	sctx := p.in(ctx, owner)
	fingerprint := intentFingerprint(request)
	if request.IdempotencyKey != nil {
		existing, err := store.FindIntentByKey(sctx, tenant, *request.IdempotencyKey)
		if err != nil {
			return nil, err
		}
		if existing != nil {
			if existing.Fingerprint == nil || *existing.Fingerprint != fingerprint {
				return nil, gateway.ErrIdempotencyConflict(*request.IdempotencyKey)
			}
			return existing, nil
		}
	}
	beneficiary := ""
	if request.OnBehalfOf != nil {
		if !owner.IsCentral() || *request.OnBehalfOf == "" {
			return nil, gateway.ErrInvalidRequest("only the central application collects on behalf of a tenant")
		}
		if tenants := p.e.Tenancy(); tenants != nil {
			if _, found, err := tenants.Tenant(ctx, *request.OnBehalfOf); err != nil {
				return nil, gateway.ErrFramework("%v", err)
			} else if !found {
				return nil, gateway.ErrNotFound("tenant `" + *request.OnBehalfOf + "`")
			}
		}
		beneficiary = *request.OnBehalfOf
	}
	reference := "pi_" + gateway.NewReference()[4:]
	template := *request
	template.Reference = ""
	template.IdempotencyKey = nil
	intent, err := store.InsertIntent(sctx, store.NewIntent{
		TenantID: tenant, Reference: reference, IdempotencyKey: request.IdempotencyKey,
		Fingerprint: fingerprint, Amount: request.Amount, Description: request.Description,
		Customer: gateway.ToValue(request.Customer), Items: gateway.ToValue(request.Items),
		Metadata: request.Metadata, Template: gateway.ToValue(&template), BeneficiaryID: beneficiary,
	})
	if err != nil || intent != nil {
		return intent, err
	}
	// Lost a race on the idempotency key.
	key := ""
	if request.IdempotencyKey != nil {
		key = *request.IdempotencyKey
	}
	existing, err := store.FindIntentByKey(sctx, tenant, key)
	if err != nil {
		return nil, err
	}
	if existing == nil {
		return nil, gateway.ErrIdempotencyConflict(key)
	}
	return existing, nil
}

// Intent is an intent of this scope by reference (nil when there is none).
func (p *Payments) Intent(ctx context.Context, reference string) (*store.PaymentIntent, error) {
	owner := p.Owner(ctx)
	return store.FindIntent(p.in(ctx, owner), owner.Key(), reference)
}

func (p *Payments) intentOrFail(ctx context.Context, reference string) (*store.PaymentIntent, error) {
	intent, err := p.Intent(ctx, reference)
	if err != nil {
		return nil, err
	}
	if intent == nil {
		return nil, gateway.ErrNotFound("payment intent `" + reference + "`")
	}
	return intent, nil
}

// Attempts are the attempts of an intent, oldest first.
func (p *Payments) Attempts(ctx context.Context, intentReference string) ([]*store.PaymentTransaction, error) {
	intent, err := p.intentOrFail(ctx, intentReference)
	if err != nil {
		return nil, err
	}
	return store.IntentAttempts(p.in(ctx, p.Owner(ctx)), intent.ID)
}

// CancelIntent cancels an open intent (no new attempts start; attempts already started still
// settle, and a late payment is flagged for review).
func (p *Payments) CancelIntent(ctx context.Context, intentReference string) (*store.PaymentIntent, error) {
	intent, err := p.intentOrFail(ctx, intentReference)
	if err != nil {
		return nil, err
	}
	sctx := p.in(ctx, p.Owner(ctx))
	err = store.Transaction(sctx, func(ctx context.Context) error {
		current, err := store.LockIntent(ctx, intent.ID)
		if err != nil {
			return err
		}
		if current.Status == "paid" {
			return gateway.ErrInvalidState(current.Reference, "paid", "cancelled")
		}
		return store.UpdateIntent(ctx, intent.ID, db.Values{"status": "cancelled"})
	})
	if err != nil {
		return nil, err
	}
	return p.intentOrFail(ctx, intentReference)
}

// intentTemplate is the checkout request every attempt of intent starts from: a new reference,
// no idempotency key, the intent's amount.
func intentTemplate(intent *store.PaymentIntent) (*gateway.CheckoutRequest, error) {
	var request gateway.CheckoutRequest
	if err := json.Unmarshal([]byte(intent.Template), &request); err != nil {
		return nil, gateway.ErrConfig("intent %s: %v", intent.Reference, err)
	}
	request.Reference = gateway.NewReference()
	request.IdempotencyKey = nil
	request.Amount = intent.Amount
	if request.Metadata == nil {
		request.Metadata = map[string]any{}
	}
	if request.Options == nil {
		request.Options = map[string]any{}
	}
	return &request, nil
}

// cloneRequest copies a request deeply enough to change its reference, amount, methods,
// metadata and options.
func cloneRequest(request *gateway.CheckoutRequest) *gateway.CheckoutRequest {
	out := *request
	out.Methods = slices.Clone(request.Methods)
	out.Items = slices.Clone(request.Items)
	out.Metadata = make(map[string]any, len(request.Metadata))
	for k, v := range request.Metadata {
		out.Metadata[k] = v
	}
	out.Options = make(map[string]any, len(request.Options))
	for k, v := range request.Options {
		out.Options[k] = v
	}
	return &out
}

func requireOpen(intent *store.PaymentIntent) error {
	if intent.IsOpen() {
		return nil
	}
	return gateway.ErrInvalidState(intent.Reference, intent.Status, "paid again")
}

// reusableAttempt is an attempt of intent that is still open and can be shown again (same
// gateway and method, a page or code the customer can still use). gatewayName nil and method
// nil match any.
func (p *Payments) reusableAttempt(ctx context.Context, owner gateway.Owner, intent *store.PaymentIntent, gatewayName, method *string) (*StartedPayment, error) {
	attempts, err := store.IntentAttempts(p.in(ctx, owner), intent.ID)
	if err != nil {
		return nil, err
	}
	open := func(a *store.PaymentTransaction) bool {
		return a.Status == gateway.StatusPending || a.Status == gateway.StatusRequiresAction
	}
	// An attempt still open without a page or code is being created, or its outcome is unknown
	// (a timeout): the provider may hold a payment, so no other attempt starts until
	// reconciliation settles it.
	for _, a := range attempts {
		if open(a) && a.Action == nil {
			status := "being created"
			if a.LastError != nil {
				status = "awaiting the provider's confirmation"
			}
			return nil, gateway.ErrInvalidState(a.Reference, status, "followed by another attempt of "+intent.Reference)
		}
	}
	for i := len(attempts) - 1; i >= 0; i-- {
		a := attempts[i]
		if !open(a) || a.Action == nil {
			continue
		}
		if gatewayName != nil && a.Provider != *gatewayName {
			continue
		}
		if method != nil && methodKind(a.Method) != *method {
			continue
		}
		started := startedFrom(a, *a.Action, true)
		started.Intent = intent
		return started, nil
	}
	return nil, nil
}

// CheckoutRouted collects request through the gateways of route (nil: the owner's route
// setting, else EGYPAY_ROUTE, else the default gateway), primary first; with routing rules and no
// explicit route, the rules decide.
//
// A gateway is skipped when it is unavailable, and routing moves on after a failure only when
// the provider certainly holds nothing (gateway.Error.AllowsFailover). Any other failure (a
// timeout, a server error) stops routing and is returned: the attempt stays pending for
// reconciliation, and no second gateway is charged. With an idempotency key, a repeat returns
// the open attempt instead of starting another.
func (p *Payments) CheckoutRouted(ctx context.Context, request *gateway.CheckoutRequest, route *routing.Route) (*StartedPayment, error) {
	return p.checkoutRouted(ctx, request, route, nil)
}

// CheckoutRoutedWith collects request with the scope's routing rules and an explicit routing
// context (country signals, customer groups, channel…). With no rules, this is CheckoutRouted.
func (p *Payments) CheckoutRoutedWith(ctx context.Context, request *gateway.CheckoutRequest, context *routing.RoutingContext) (*StartedPayment, error) {
	return p.checkoutRouted(ctx, request, nil, context)
}

func (p *Payments) checkoutRouted(ctx context.Context, request *gateway.CheckoutRequest, route *routing.Route, routingContext *routing.RoutingContext) (*StartedPayment, error) {
	owner := p.Owner(ctx)
	intent, err := p.openIntent(ctx, owner, request)
	if err != nil {
		return nil, err
	}
	if err := requireOpen(intent); err != nil {
		return nil, err
	}
	if started, err := p.reusableAttempt(ctx, owner, intent, nil, nil); err != nil || started != nil {
		return started, err
	}
	// An explicit route is 0.2 routing; without one, the scope's rules decide when it has any.
	if route == nil || route.IsEmpty() {
		started, err := p.checkoutByRules(ctx, owner, intent, request, routingContext)
		if err != nil || started != nil {
			return started, err
		}
	}
	var chosen routing.Route
	if route != nil && !route.IsEmpty() {
		chosen = *route
	} else {
		chosen, err = p.settingsRoute(ctx, owner)
		if err != nil {
			return nil, err
		}
	}
	template, err := intentTemplate(intent)
	if err != nil {
		return nil, err
	}
	template.Methods = slices.Clone(request.Methods)
	var skipped []routing.SkippedGateway
	var lastErr error
	for _, name := range chosen.Gateways() {
		attempt := cloneRequest(template)
		attempt.Reference = gateway.NewReference()
		reference := attempt.Reference
		started, err := p.startAttempt(ctx, owner, name, attempt, intent, nil, nil)
		if err == nil {
			started.Skipped = skipped
			started.Intent = intent
			return started, nil
		}
		if !allowsFailover(err) {
			return nil, err
		}
		p.e.log().WarnContext(ctx, "egypay routed past a gateway", "gateway", name, "error", err)
		skip, findErr := p.skippedGateway(ctx, owner, name, reference, err)
		if findErr != nil {
			return nil, findErr
		}
		skipped = append(skipped, skip)
		lastErr = err
	}
	if lastErr == nil {
		lastErr = gateway.ErrUnavailable("route", "the route names no gateway")
	}
	return nil, lastErr
}

func (p *Payments) skippedGateway(ctx context.Context, owner gateway.Owner, name, reference string, cause error) (routing.SkippedGateway, error) {
	stored, err := store.Find(p.in(ctx, owner), owner.Key(), reference)
	if err != nil {
		return routing.SkippedGateway{}, err
	}
	skip := routing.SkippedGateway{Gateway: name, Reason: cause.Error()}
	if stored != nil {
		ref := reference
		skip.Reference = &ref
	}
	return skip, nil
}

// settingsRoute is the owner's route setting, else EGYPAY_ROUTE, else the default gateway.
func (p *Payments) settingsRoute(ctx context.Context, owner gateway.Owner) (routing.Route, error) {
	s, err := p.e.OwnerSettings(ctx, owner)
	if err != nil {
		return routing.Route{}, err
	}
	if s != nil {
		return s.RouteOrder(), nil
	}
	config := p.e.config
	if len(config.Routing.Route) == 0 {
		return routing.NewRoute(config.Default), nil
	}
	return routing.NewRoute(config.Routing.Route...), nil
}

// Options are every gateway × method that could take intentReference now, for a picker: from
// the owner's route plus every gateway with credentials for the owner, each method the gateway
// offers (and is enabled for), with its label, logo, surcharge, fees and limits. Options that are
// disabled, out of range or behind an open circuit are included with Available false and the
// reason; gateways without credentials are left out.
func (p *Payments) Options(ctx context.Context, intentReference string) ([]GatewayOption, error) {
	intent, err := p.intentOrFail(ctx, intentReference)
	if err != nil {
		return nil, err
	}
	owner := p.Owner(ctx)
	if options, err := p.optionsByRules(ctx, owner, intent); err != nil || options != nil {
		return options, err
	}
	var names []string
	s, err := p.e.OwnerSettings(ctx, owner)
	if err != nil {
		return nil, err
	}
	if s != nil {
		names = s.RouteOrder().Gateways()
	} else {
		names = slices.Clone(p.e.config.Routing.Route)
	}
	for _, name := range p.e.config.DriverNames() {
		if !slices.Contains(names, name) {
			names = append(names, name)
		}
	}
	schedule := p.e.Fees()
	options := []GatewayOption{}
	for _, name := range names {
		driver, err := p.DriverFor(ctx, owner, name)
		if err != nil {
			continue
		}
		config := driver.Config()
		// A gateway without this owner's credentials isn't an option at all.
		if len(driver.Gateway().ConfigKeys().Missing(config)) > 0 {
			continue
		}
		allowed := config.Methods()
		isAllowed := func(kind string) bool { return len(allowed) == 0 || slices.Contains(allowed, kind) }
		// A provider that lists its own methods (with its own customer charges) for this amount
		// is asked; when it can't answer, the static method list stands.
		closed := driver.CircuitClosed(ctx)
		var listed []gateway.ProviderMethod
		if closed {
			listed, err = driver.Gateway().ProviderMethods(ctx, config, intent.Amount)
			if err != nil {
				p.e.log().WarnContext(ctx, "egypay provider method list failed", "gateway", name, "error", err)
				listed = nil
			}
		}
		type row struct {
			method string
			listed *gateway.ProviderMethod
		}
		var rows []row
		if len(listed) == 0 {
			for _, method := range driver.Capabilities().Methods {
				if isAllowed(method) {
					rows = append(rows, row{method: method})
				}
			}
		} else {
			for i := range listed {
				if isAllowed(listed[i].Method.Kind()) {
					rows = append(rows, row{method: listed[i].Method.Kind(), listed: &listed[i]})
				}
			}
		}
		currency := intent.Amount.Currency
		for _, r := range rows {
			surcharge := schedule.SurchargeFor(name, intent.Amount, r.method)
			total := gateway.NewMoney(saturatingAdd(intent.Amount.Minor, surcharge.Minor), currency)
			check := availability(driver, total, []string{r.method}, true)
			if check == nil && !closed {
				check = gateway.ErrCircuitOpen(name)
			}
			option := GatewayOption{
				Gateway: name, Driver: config.Driver, Label: config.Label(), Logo: config.Logo(),
				Method: r.method, Fees: schedule.Quote(name, total, r.method, false),
				Total: total, Surcharge: surcharge,
				Available: check == nil && intent.IsOpen(),
			}
			if minor, ok := config.MinMinor(); ok {
				m := gateway.NewMoney(minor, currency)
				option.Min = &m
			}
			if minor, ok := config.MaxMinor(); ok {
				m := gateway.NewMoney(minor, currency)
				option.Max = &m
			}
			switch {
			case check != nil:
				reason := check.Error()
				option.Reason = &reason
			case !intent.IsOpen():
				reason := "the intent is " + intent.Status
				option.Reason = &reason
			}
			if r.listed != nil {
				method := r.listed.Method
				option.ProviderMethod = &method
				label := r.listed.Label
				option.ProviderLabel = &label
				if r.listed.Total.Currency == currency {
					charge := gateway.NewMoney(max(r.listed.Total.Minor-intent.Amount.Minor, 0), currency)
					option.ProviderCharge = &charge
				}
			}
			options = append(options, option)
		}
	}
	return options, nil
}

func saturatingAdd(a, b int64) int64 {
	sum := a + b
	if (b > 0 && sum < a) || (b < 0 && sum > a) {
		if b > 0 {
			return 1<<63 - 1
		}
		return -1 << 63
	}
	return sum
}

// Execute runs the customer's choice for intentReference: an attempt on the chosen gateway with
// the chosen method (and the gateway's surcharge added). Choosing the same gateway and method
// again returns the open attempt instead of starting another. No failover: the customer chose
// this gateway.
func (p *Payments) Execute(ctx context.Context, intentReference string, selection Selection) (*StartedPayment, error) {
	intent, err := p.intentOrFail(ctx, intentReference)
	if err != nil {
		return nil, err
	}
	if err := requireOpen(intent); err != nil {
		return nil, err
	}
	owner := p.Owner(ctx)
	kind := methodKind(selection.Method)
	if started, err := p.reusableAttempt(ctx, owner, intent, &selection.Gateway, &kind); err != nil || started != nil {
		return started, err
	}
	request, err := intentTemplate(intent)
	if err != nil {
		return nil, err
	}
	if selection.Method != nil {
		request.Methods = []gateway.Method{*selection.Method}
	}
	for k, v := range selection.Options {
		request.Options[k] = v
	}
	chosen := ""
	if selection.Method != nil {
		chosen = selection.Method.Kind()
	}
	if started, err := p.executeByRules(ctx, owner, intent, cloneRequest(request), selection.Gateway, chosen); err != nil || started != nil {
		return started, err
	}
	extra := p.e.Fees().SurchargeFor(selection.Gateway, intent.Amount, chosen)
	if extra.Minor > 0 {
		request.Amount = gateway.NewMoney(saturatingAdd(intent.Amount.Minor, extra.Minor), intent.Amount.Currency)
		request.Metadata["egypay_surcharge_minor"] = extra.Minor
	}
	started, err := p.startAttempt(ctx, owner, selection.Gateway, request, intent, nil, nil)
	if err != nil {
		return nil, err
	}
	started.Intent = intent
	return started, nil
}

// intentAllowsCompletion refuses a completion call (a PayPal capture) while another attempt of
// the same intent holds a claim or has paid it. Call it inside the transaction that claims.
func intentAllowsCompletion(ctx context.Context, payment *store.PaymentTransaction) (bool, error) {
	if payment.IntentID == nil {
		return true, nil
	}
	// The payment's row first, then the intent's: the order a status report takes them in, so a
	// completion claim and a settlement of the same attempt never wait on each other.
	if _, err := store.Lock(ctx, payment.ID); err != nil {
		return false, err
	}
	intent, err := store.LockIntent(ctx, *payment.IntentID)
	if err != nil {
		return false, err
	}
	if intent.PaidTransactionID != nil && *intent.PaidTransactionID != payment.ID {
		return false, nil
	}
	others, err := store.IntentAttempts(ctx, *payment.IntentID)
	if err != nil {
		return false, err
	}
	for _, other := range others {
		if other.ID != payment.ID && other.CompletionRequestedAt != nil &&
			other.Status != gateway.StatusFailed && other.Status != gateway.StatusExpired && other.Status != gateway.StatusCancelled {
			return false, nil
		}
	}
	return true, nil
}

// intentReview is the review reason of a status report for an attempt of an intent: a payer
// from another country than the one the route was chosen for, and a second paid attempt (the
// first paid attempt pays the intent). Runs under the payment's row lock.
func intentReview(ctx context.Context, current *store.PaymentTransaction, u *update, transition bool, target gateway.Status, review string) (string, error) {
	if current.IntentID == nil {
		return review, nil
	}
	join := func(reason string) {
		if review == "" {
			review = reason
		} else {
			review += "; " + reason
		}
	}
	reported := ""
	if u.payerCountry != nil {
		reported = normalizeCountry(*u.payerCountry)
	}
	paidFrom := ""
	switch {
	case transition && target == gateway.StatusPaid:
		paidFrom = reported
		if paidFrom == "" && current.PayerCountry != nil {
			paidFrom = *current.PayerCountry
		}
	case !transition && current.Status.IsPaid() && current.PayerCountry == nil:
		paidFrom = reported
	}
	if paidFrom != "" {
		intent, err := store.FindIntentID(ctx, *current.IntentID)
		if err != nil {
			return "", err
		}
		if intent != nil && intent.RoutingDecision != nil {
			var plan routing.Plan
			if json.Unmarshal([]byte(*intent.RoutingDecision), &plan) == nil &&
				plan.CountrySensitive && plan.Country.Value != nil && *plan.Country.Value != paidFrom {
				join(fmt.Sprintf("country_mismatch: routed %s, card %s", *plan.Country.Value, paidFrom))
			}
		}
	}
	if transition && target == gateway.StatusPaid {
		intent, err := store.LockIntent(ctx, *current.IntentID)
		if err != nil {
			return "", err
		}
		won := false
		if intent.PaidTransactionID != nil {
			won = *intent.PaidTransactionID == current.ID
		} else if won, err = store.ClaimIntentPaid(ctx, intent.ID, current.ID); err != nil {
			return "", err
		}
		if !won {
			join(fmt.Sprintf("intent %s was already paid by another attempt: the customer paid twice", intent.Reference))
		}
	}
	return review, nil
}

// RefundInBase refunds an amount in the intent's (base) currency from a payment collected in
// another one: the presentment amount is the proportional share (exact, half-up), and the last
// refund takes exactly what is left so the totals match. A payment in its intent's currency is
// refunded as is.
func (p *Payments) RefundInBase(ctx context.Context, reference string, baseAmount gateway.Money, request *gateway.RefundRequest) (*store.PaymentRefund, error) {
	payment, err := p.FindOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	out := *request
	if payment.BaseAmount == nil {
		out.Amount = baseAmount
		return p.Refund(ctx, reference, &out)
	}
	sctx := p.in(ctx, payment.Owner())
	refunds, err := store.RefundsOf(sctx, payment.ID)
	if err != nil {
		return nil, err
	}
	var baseBefore, presentmentBefore int64
	for _, refund := range refunds {
		if refund.Status == "failed" || refund.RefundReference == request.RefundReference {
			continue
		}
		if refund.BaseAmountMinor != nil {
			baseBefore += *refund.BaseAmountMinor
		}
		presentmentBefore += refund.AmountMinor
	}
	share, err := fx.RefundShare(*payment.BaseAmount, payment.Amount, baseAmount,
		gateway.NewMoney(baseBefore, payment.BaseAmount.Currency),
		gateway.NewMoney(presentmentBefore, payment.Amount.Currency))
	if err != nil {
		if fe, ok := err.(fx.Error); ok {
			return nil, fe.Gateway()
		}
		return nil, err
	}
	out.Amount = share
	refund, err := p.Refund(ctx, reference, &out)
	if err != nil {
		return nil, err
	}
	if err := store.SetRefundBase(sctx, refund.ID, baseAmount.Minor); err != nil {
		return nil, err
	}
	minor := baseAmount.Minor
	refund.BaseAmountMinor = &minor
	return refund, nil
}
