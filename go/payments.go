package egypay

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"strings"
	"time"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/routing"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// StartedPayment is a checkout's outcome: the stored payment and what the frontend does next.
type StartedPayment struct {
	Payment  *store.PaymentTransaction
	Checkout *gateway.Checkout
	// Replayed is true when an idempotency key returned an earlier checkout.
	Replayed bool
	// Intent is the intent the payment is an attempt of (routed checkouts and the picker).
	Intent *store.PaymentIntent
	// Skipped are the gateways a routed checkout passed over before this one, in order.
	Skipped []routing.SkippedGateway
}

// Frontend is what a frontend needs to continue the checkout.
func (s *StartedPayment) Frontend() map[string]any { return s.Checkout.Frontend() }

// ReconcileFailure is a payment reconciliation could not inquire.
type ReconcileFailure struct {
	Reference string
	Error     string
}

// ReconcileReport is what a reconciliation did.
type ReconcileReport struct {
	Checked int
	Changed int
	Failed  []ReconcileFailure
}

// update is a reported status change, from a webhook, an inquiry, an operation or a person.
type update struct {
	status            gateway.Status
	rawStatus         *string
	amount            *gateway.Money
	refunded          *gateway.Money
	providerReference *string
	transactionID     *string
	method            *gateway.Method
	payload           any
	source            store.Source
	note              *string
	policy            gateway.AmountPolicy
	card              *gateway.CardToken
	payerCountry      *string
	settled           *gateway.Money
	customerPaid      *gateway.Money
}

func statusUpdate(status gateway.Status, source store.Source) update {
	return update{status: status, source: source, policy: gateway.AmountExact}
}

func fromInquiry(inquiry *gateway.Inquiry) update {
	raw := inquiry.RawStatus
	return update{
		status: inquiry.Status, rawStatus: &raw, amount: inquiry.Amount, refunded: inquiry.Refunded,
		providerReference: inquiry.ProviderReference, transactionID: inquiry.TransactionID,
		method: inquiry.Method, payload: inquiry.Raw, source: store.SourceInquiry,
		policy: gateway.AmountExact, card: inquiry.Card, payerCountry: inquiry.PayerCountry,
		settled: inquiry.Settled, customerPaid: inquiry.CustomerPaid,
	}
}

// fromWebhook: a refund or void event's amount is the refund's, not the payment's, so it is
// checked only for payment events.
func fromWebhook(event *gateway.WebhookEvent) update {
	raw := event.RawStatus
	u := update{
		status: event.Status, rawStatus: &raw, providerReference: event.ProviderReference,
		transactionID: event.TransactionID, method: event.Method, payload: event.Raw,
		source: store.SourceWebhook, policy: gateway.AmountExact, payerCountry: event.PayerCountry,
	}
	if event.Kind == gateway.WebhookPayment {
		u.amount = event.Amount
		u.card = event.Card
	}
	return u
}

// applied is the outcome of applying an update.
type applied struct {
	payment  *store.PaymentTransaction
	changed  bool
	mismatch bool
}

// Fingerprint identifies what a checkout asked for, so an idempotency key reused for a
// different payment is refused: sha256 of "provider|amount minor|currency|method kinds".
func Fingerprint(provider string, request *gateway.CheckoutRequest) string {
	kinds := make([]string, 0, len(request.Methods))
	for _, m := range request.Methods {
		kinds = append(kinds, m.Kind())
	}
	text := fmt.Sprintf("%s|%d|%s|%s", provider, request.Amount.Minor, request.Amount.Currency, strings.Join(kinds, ","))
	sum := sha256.Sum256([]byte(text))
	return hex.EncodeToString(sum[:])
}

func timestampColumn(status gateway.Status) string {
	switch status {
	case gateway.StatusAuthorized:
		return "authorized_at"
	case gateway.StatusPaid:
		return "paid_at"
	case gateway.StatusFailed:
		return "failed_at"
	case gateway.StatusRefunded, gateway.StatusPartiallyRefunded:
		return "refunded_at"
	case gateway.StatusVoided:
		return "voided_at"
	case gateway.StatusExpired:
		return "expired_at"
	case gateway.StatusCancelled:
		return "cancelled_at"
	}
	return ""
}

func refundStatus(refunded, amount int64) gateway.Status {
	if refunded >= amount {
		return gateway.StatusRefunded
	}
	return gateway.StatusPartiallyRefunded
}

// Payments stores payments and keeps them in step with the providers: checkouts, inquiries,
// webhooks, refunds, voids, captures, cancellations and reconciliation. It works on one scope's
// records (the current owner by default).
type Payments struct {
	e     *Egypay
	scope Scope
}

// Payments is the payment service on the current owner's records.
func (e *Egypay) Payments() *Payments { return &Payments{e: e, scope: ScopeCurrent} }

// Egypay is the manager.
func (p *Payments) Egypay() *Egypay { return p.e }

// Scope is the service on another scope's records.
func (p *Payments) Scope(scope Scope) *Payments { return &Payments{e: p.e, scope: scope} }

// CurrentScope is the service's scope.
func (p *Payments) CurrentScope() Scope { return p.scope }

// Owner is the owner the service's scope stands for in ctx.
func (p *Payments) Owner(ctx context.Context) gateway.Owner { return OwnerOf(ctx, p.scope) }

// in is ctx bound to the database owner's records live in, running as owner.
func (p *Payments) in(ctx context.Context, owner gateway.Owner) context.Context {
	return WithTenant(p.e.storage(ctx, owner), owner.Key())
}

func (p *Payments) url(kind, provider string, owner gateway.Owner) string {
	config := p.e.config
	url := strings.TrimRight(config.AppURL, "/") + "/" + config.Prefix + "/" + kind + "/" + provider
	if !owner.IsCentral() {
		url += "/" + owner.Key()
	}
	return url
}

// WebhookURL is the webhook URL of a gateway for the service's owner.
func (p *Payments) WebhookURL(ctx context.Context, provider string) string {
	return p.url("webhooks", provider, p.Owner(ctx))
}

// ReturnURL is the return URL of a gateway for the service's owner.
func (p *Payments) ReturnURL(ctx context.Context, provider string) string {
	return p.url("return", provider, p.Owner(ctx))
}

// DriverFor is a gateway with owner's credentials.
func (p *Payments) DriverFor(ctx context.Context, owner gateway.Owner, name string) (*Driver, error) {
	driver, err := p.e.DriverFor(ctx, owner, name)
	if err != nil {
		return nil, err
	}
	return p.e.withOwnerSettings(ctx, owner, driver)
}

// Checkout starts a payment on provider ("" for the default gateway): it reserves the row,
// calls the provider outside any transaction and stores the outcome.
func (p *Payments) Checkout(ctx context.Context, provider string, request *gateway.CheckoutRequest) (*StartedPayment, error) {
	owner := p.Owner(ctx)
	if provider == "" {
		provider = p.e.DefaultDriverName(WithTenant(ctx, owner.Key()))
	}
	return p.start(ctx, owner, provider, request, nil)
}

func (p *Payments) start(ctx context.Context, owner gateway.Owner, provider string, request *gateway.CheckoutRequest, savedCard *gateway.CardToken) (*StartedPayment, error) {
	return p.startAttempt(ctx, owner, provider, request, nil, savedCard, nil)
}

// startAttempt is start for an attempt of intent (nil: a plain checkout); routed carries what a
// rules-routed attempt records.
func (p *Payments) startAttempt(ctx context.Context, owner gateway.Owner, provider string, request *gateway.CheckoutRequest,
	intent *store.PaymentIntent, savedCard *gateway.CardToken, routed *routedColumns) (*StartedPayment, error) {
	if err := request.Validate(); err != nil {
		return nil, err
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
	driver, err := p.DriverFor(ctx, owner, provider)
	if err != nil {
		return nil, err
	}
	kinds := make([]string, 0, len(request.Methods))
	for _, m := range request.Methods {
		kinds = append(kinds, m.Kind())
	}
	// A rules-routed attempt was checked against per-currency limits by the decision; the 0.2
	// min_minor/max_minor options apply to the intent's own currency there.
	if err := availability(driver, request.Amount, kinds, routed == nil); err != nil {
		return nil, err
	}
	if !driver.CircuitClosed(ctx) {
		return nil, gateway.ErrCircuitOpen(provider)
	}
	tenant := owner.Key()
	fingerprint := Fingerprint(provider, request)
	sctx := p.in(ctx, owner)

	if intent == nil && request.IdempotencyKey != nil {
		key := *request.IdempotencyKey
		existing, err := store.FindByIdempotencyKey(sctx, tenant, key)
		if err != nil {
			return nil, err
		}
		if existing != nil {
			started, err := replay(existing, fingerprint, key)
			if err != nil {
				return nil, err
			}
			if started != nil {
				return started, nil
			}
			if err := store.DeleteByIdempotencyKey(sctx, tenant, key); err != nil {
				return nil, err
			}
		}
	}

	if request.WebhookURL == nil {
		u := p.url("webhooks", provider, owner)
		request.WebhookURL = &u
	}
	if request.ReturnURL == nil {
		u := p.url("return", provider, owner)
		request.ReturnURL = &u
	}
	// A provider that keeps customers (Stripe) reuses the one it made for this customer.
	if err := withProviderCustomer(sctx, tenant, provider, request); err != nil {
		return nil, err
	}
	metadata := map[string]any{}
	for k, v := range request.Metadata {
		metadata[k] = v
	}
	if v, ok := request.Options["save_card"]; ok && (v == true || v == "true") {
		metadata["egypay_save_card"] = true
	}
	var method *gateway.Method
	if m, ok := request.PrimaryMethod(); ok {
		method = &m
	}
	newTransaction := store.NewTransaction{
		TenantID: tenant, Provider: provider, Driver: driver.Config().Driver,
		Reference: request.Reference, IdempotencyKey: request.IdempotencyKey,
		Fingerprint: fingerprint, Amount: request.Amount, Method: method,
		Description: request.Description, Customer: gateway.ToValue(request.Customer),
		Metadata: metadata, BeneficiaryID: beneficiary,
	}
	routed.fill(&newTransaction, intent)
	id, reserved, err := store.InsertTransaction(sctx, newTransaction)
	if err != nil {
		return nil, err
	}
	if !reserved {
		// Lost a race on the idempotency key, or the reference is taken.
		if request.IdempotencyKey != nil {
			existing, err := store.FindByIdempotencyKey(sctx, tenant, *request.IdempotencyKey)
			if err != nil {
				return nil, err
			}
			if existing != nil {
				started, err := replay(existing, fingerprint, *request.IdempotencyKey)
				if err != nil {
					return nil, err
				}
				if started != nil {
					return started, nil
				}
			}
		}
		return nil, gateway.ErrInvalidRequest("payment reference `%s` is already used", request.Reference)
	}

	var checkout *gateway.Checkout
	if savedCard != nil {
		checkout, err = driver.ChargeSaved(ctx, request, savedCard)
	} else {
		checkout, err = driver.Checkout(ctx, request)
	}
	if err != nil {
		if recordErr := p.recordFailedStart(sctx, id, err); recordErr != nil {
			return nil, errors.Join(err, recordErr)
		}
		return nil, err
	}

	settled := checkout.Status == gateway.StatusPaid || checkout.Status == gateway.StatusAuthorized
	created := checkout.Status
	var out outbox
	err = store.Transaction(sctx, func(ctx context.Context) error {
		out = outbox{}
		if err := store.Update(ctx, id, db.Values{
			"provider_reference": nullable(checkout.ProviderReference),
			"action":             store.JSONText(checkout.Action),
			"raw_request":        store.JSONText(checkout.RawRequest),
			"raw_response":       store.JSONText(checkout.RawResponse),
		}); err != nil {
			return err
		}
		// A webhook may already have moved the payment on: only a payment still pending takes
		// the creation status.
		if created == gateway.StatusRequiresAction {
			if _, err := store.UpdateIfStatus(ctx, id, gateway.StatusPending, db.Values{"status": string(created)}); err != nil {
				return err
			}
		}
		to := created
		if settled {
			to = gateway.StatusPending
		}
		history, err := store.RecordEvent(ctx, id, nil, to, store.SourceCheckout, nil, nil, nil)
		if err != nil {
			return err
		}
		payment, err := store.FindID(ctx, id)
		if err != nil {
			return err
		}
		if payment != nil {
			return out.mirror(ctx, payment, history)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	p.deliver(sctx, owner, out)
	var payment *store.PaymentTransaction
	if settled {
		// A charge that settled on creation (a saved card): through the same checks and events as
		// a webhook.
		u := statusUpdate(created, store.SourceCheckout)
		u.policy = driver.Config().AmountPolicy()
		amount := checkout.Amount
		u.amount = &amount
		u.providerReference = checkout.ProviderReference
		result, err := p.apply(ctx, owner, id, u)
		if err != nil {
			return nil, err
		}
		payment = result.payment
	} else {
		payment, err = store.FindID(sctx, id)
		if err != nil {
			return nil, err
		}
		if payment == nil {
			return nil, gateway.ErrNotFound("payment `" + request.Reference + "`")
		}
	}
	p.e.log().InfoContext(ctx, "egypay checkout stored", "provider", provider, "reference", payment.Reference, "status", string(payment.Status))
	return &StartedPayment{Payment: payment, Checkout: checkout}, nil
}

func nullable(s *string) any {
	if s == nil {
		return nil
	}
	return *s
}

func (p *Payments) recordFailedStart(ctx context.Context, id int64, cause error) error {
	message := cause.Error()
	ambiguous := false
	if ge := gateway.AsError(cause); ge != nil {
		ambiguous = ge.IsAmbiguous()
	}
	pendingStatus := gateway.StatusPending
	return store.Transaction(ctx, func(ctx context.Context) error {
		if ambiguous {
			if err := store.Update(ctx, id, db.Values{"last_error": message}); err != nil {
				return err
			}
			note := "outcome unknown, left for reconciliation: " + message
			_, err := store.RecordEvent(ctx, id, &pendingStatus, gateway.StatusPending, store.SourceCheckout, nil, &note, nil)
			return err
		}
		if err := store.Update(ctx, id, db.Values{
			"status":     string(gateway.StatusFailed),
			"failed_at":  store.Now(ctx),
			"last_error": message,
		}); err != nil {
			return err
		}
		_, err := store.RecordEvent(ctx, id, &pendingStatus, gateway.StatusFailed, store.SourceCheckout, nil, &message, nil)
		return err
	})
}

// replay answers a checkout whose idempotency key was used before: the earlier checkout (same
// request), nil to start again (the earlier one failed before reaching the provider), or an
// error.
func replay(existing *store.PaymentTransaction, fingerprint, key string) (*StartedPayment, error) {
	if existing.Fingerprint == nil || *existing.Fingerprint != fingerprint {
		return nil, gateway.ErrIdempotencyConflict(key)
	}
	if existing.Action == nil {
		if existing.Status == gateway.StatusFailed {
			return nil, nil
		}
		status := "being created"
		if existing.LastError != nil {
			status = "awaiting the provider's confirmation"
		}
		return nil, gateway.ErrInvalidState(existing.Reference, status, "checked out again")
	}
	return startedFrom(existing, *existing.Action, true), nil
}

func startedFrom(payment *store.PaymentTransaction, action gateway.Action, replayed bool) *StartedPayment {
	return &StartedPayment{
		Payment: payment,
		Checkout: &gateway.Checkout{
			Provider: payment.Provider, Reference: payment.Reference,
			ProviderReference: payment.ProviderReference, Status: payment.Status, Action: action,
			Amount: payment.Amount, RawRequest: payment.RawRequest, RawResponse: payment.RawResponse,
		},
		Replayed: replayed,
	}
}

// Find is the payment with reference (nil when there is none).
func (p *Payments) Find(ctx context.Context, reference string) (*store.PaymentTransaction, error) {
	owner := p.Owner(ctx)
	return store.Find(p.in(ctx, owner), owner.Key(), reference)
}

// FindOrFail is the payment with reference (`not_found` when there is none).
func (p *Payments) FindOrFail(ctx context.Context, reference string) (*store.PaymentTransaction, error) {
	payment, err := p.Find(ctx, reference)
	if err != nil {
		return nil, err
	}
	if payment == nil {
		return nil, gateway.ErrNotFound("payment `" + reference + "`")
	}
	return payment, nil
}

// History is a payment's status history, oldest first.
func (p *Payments) History(ctx context.Context, reference string) ([]store.TransactionEvent, error) {
	payment, err := p.FindOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	return store.History(p.in(ctx, payment.Owner()), payment.ID)
}

// Refunds are a payment's refunds, oldest first.
func (p *Payments) Refunds(ctx context.Context, reference string) ([]store.PaymentRefund, error) {
	payment, err := p.FindOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	return store.RefundsOf(p.in(ctx, payment.Owner()), payment.ID)
}

// Outbox are a payment's outbox entries, oldest first.
func (p *Payments) Outbox(ctx context.Context, reference string) ([]store.OutboxEntry, error) {
	payment, err := p.FindOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	return store.OutboxFor(p.in(ctx, payment.Owner()), payment.ID)
}

// Sync inquires the provider and applies what it reports.
func (p *Payments) Sync(ctx context.Context, reference string) (*store.PaymentTransaction, error) {
	payment, err := p.FindOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	result, err := p.syncPayment(ctx, payment)
	if err != nil {
		return nil, err
	}
	return result.payment, nil
}

// rememberIDs stores the provider's ids a verified webhook named, when the payment lacks them.
func (p *Payments) rememberIDs(ctx context.Context, payment *store.PaymentTransaction, providerReference, transactionID *string) (*store.PaymentTransaction, error) {
	values := db.Values{}
	if payment.ProviderReference == nil && providerReference != nil && *providerReference != "" {
		values["provider_reference"] = *providerReference
	}
	if payment.TransactionID == nil && transactionID != nil && *transactionID != "" {
		values["transaction_id"] = *transactionID
	}
	if len(values) == 0 {
		return payment, nil
	}
	sctx := p.in(ctx, payment.Owner())
	if err := store.Update(sctx, payment.ID, values); err != nil {
		return nil, err
	}
	found, err := store.FindID(sctx, payment.ID)
	if err != nil {
		return nil, err
	}
	if found == nil {
		return nil, gateway.ErrNotFound(fmt.Sprintf("payment #%d", payment.ID))
	}
	return found, nil
}

func (p *Payments) syncPayment(ctx context.Context, payment *store.PaymentTransaction) (applied, error) {
	if payment.IsMirror() {
		return applied{}, gateway.ErrInvalidState(payment.Reference, "a mirror", "inquired (it follows the collecting payment)")
	}
	owner := payment.Owner()
	driver, err := p.DriverFor(ctx, owner, payment.Provider)
	if err != nil {
		return applied{}, err
	}
	inquiry, err := driver.Inquire(ctx, payment.PaymentRef())
	if err != nil {
		return applied{}, err
	}
	if inquiry.Completion != nil && (inquiry.Status == gateway.StatusPending || inquiry.Status == gateway.StatusRequiresAction) {
		completed, err := p.completeOnce(ctx, owner, payment, driver)
		if err != nil {
			return applied{}, err
		}
		if completed != nil {
			inquiry = completed
		}
	}
	u := fromInquiry(inquiry)
	u.policy = driver.Config().AmountPolicy()
	return p.apply(ctx, owner, payment.ID, u)
}

// completeOnce asks the provider to complete a payment that needs it, once (claimed under the
// row, so parallel inquiries don't complete twice).
func (p *Payments) completeOnce(ctx context.Context, owner gateway.Owner, payment *store.PaymentTransaction, driver *Driver) (*gateway.Inquiry, error) {
	const staleSeconds = 120
	sctx := p.in(ctx, owner)
	claimed := false
	if err := store.Transaction(sctx, func(ctx context.Context) error {
		if ok, err := intentAllowsCompletion(ctx, payment); err != nil || !ok {
			return err
		}
		var err error
		claimed, err = store.ClaimCompletion(ctx, payment.ID, staleSeconds)
		return err
	}); err != nil {
		return nil, err
	}
	if !claimed {
		return nil, nil
	}
	inquiry, err := driver.Complete(ctx, payment.PaymentRef())
	if err != nil {
		if ge := gateway.AsError(err); ge == nil || !ge.IsAmbiguous() {
			// The provider certainly did nothing: the next sync may try again.
			if resetErr := store.Update(sctx, payment.ID, db.Values{"completion_requested_at": nil}); resetErr != nil {
				return nil, resetErr
			}
		}
		return nil, err
	}
	return inquiry, nil
}

// apply applies an update under the payment's row lock and delivers the events it produced.
func (p *Payments) apply(ctx context.Context, owner gateway.Owner, id int64, u update) (applied, error) {
	sctx := p.in(ctx, owner)
	var result applied
	var out outbox
	err := store.Transaction(sctx, func(ctx context.Context) error {
		var err error
		result, out, err = applyLocked(ctx, id, u)
		if err != nil {
			return err
		}
		return p.keepCard(ctx, u, result)
	})
	if err != nil {
		return applied{}, err
	}
	p.deliver(sctx, owner, out)
	return result, nil
}

// Refund refunds (part of) a payment. The amount is reserved under the payment's row before the
// provider is called, so parallel refunds never exceed it; a refund reference already used
// returns that refund.
func (p *Payments) Refund(ctx context.Context, reference string, request *gateway.RefundRequest) (*store.PaymentRefund, error) {
	payment, err := p.FindOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	owner := payment.Owner()
	if payment.IsMirror() {
		return nil, gateway.ErrInvalidState(payment.Reference, "a mirror", "refunded here (refund the collecting payment)")
	}
	if request.Amount.Minor <= 0 {
		return nil, gateway.ErrInvalidRequest("a refund amount must be positive")
	}
	if request.Amount.Currency != payment.Amount.Currency {
		return nil, gateway.ErrInvalidRequest("a %s payment cannot be refunded in %s", payment.Amount.Currency, request.Amount.Currency)
	}
	if request.RefundReference == "" {
		request.RefundReference = "ref_" + gateway.RandomToken(24)
	}
	sctx := p.in(ctx, owner)
	existing, err := store.FindRefund(sctx, payment.TenantID, request.RefundReference)
	if err != nil {
		return nil, err
	}
	if existing != nil {
		if existing.PaymentTransactionID != payment.ID || existing.AmountMinor != request.Amount.Minor {
			return nil, gateway.ErrIdempotencyConflict(request.RefundReference)
		}
		return existing, nil
	}
	driver, err := p.DriverFor(ctx, owner, payment.Provider)
	if err != nil {
		return nil, err
	}
	caps := driver.Capabilities()
	if !caps.Supports(gateway.OpRefund) {
		return nil, gateway.ErrUnsupported(driver.Config().Driver, gateway.OpRefund)
	}
	refundReference := request.RefundReference
	var reserved *store.PaymentRefund
	err = store.Transaction(sctx, func(ctx context.Context) error {
		current, err := store.Lock(ctx, payment.ID)
		if err != nil {
			return err
		}
		if current.Status != gateway.StatusPaid && current.Status != gateway.StatusPartiallyRefunded {
			return gateway.ErrInvalidState(current.Reference, string(current.Status), "refunded")
		}
		refunds, err := store.RefundsOf(ctx, current.ID)
		if err != nil {
			return err
		}
		var inFlight int64
		for _, r := range refunds {
			if r.Status == "pending" {
				inFlight += r.AmountMinor
			}
		}
		refundable := current.Amount.Minor - current.Refunded.Minor - inFlight
		if request.Amount.Minor > refundable {
			return gateway.ErrRefundExceedsPaid(request.Amount.Decimal(), gateway.NewMoney(max(refundable, 0), current.Amount.Currency).Decimal())
		}
		if !caps.PartialRefunds && request.Amount.Minor != refundable {
			return gateway.ErrInvalidRequest("`%s` only refunds the full remaining amount", current.Provider)
		}
		reserved, err = store.InsertRefund(ctx, current, refundReference, &refundReference, request.Amount, request.Reason)
		if err != nil {
			return err
		}
		if reserved == nil {
			return gateway.ErrIdempotencyConflict(refundReference)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	result, err := driver.Refund(ctx, payment.PaymentRef(), request)
	if err != nil {
		// A timeout or an unreadable answer may hide a refund the provider made: the reservation
		// stays pending until CompleteRefund settles it, so a retry can't refund twice. A clear
		// refusal releases it.
		status := "failed"
		if ge := gateway.AsError(err); ge != nil && ge.IsAmbiguous() {
			status = "pending"
		}
		if updateErr := store.UpdateRefund(sctx, reserved.ID, db.Values{"status": status, "last_error": err.Error()}); updateErr != nil {
			return nil, errors.Join(err, updateErr)
		}
		return nil, err
	}
	return p.finishRefund(ctx, owner, reserved, result.Status, result.ProviderID, result.Raw)
}

// CompleteRefund settles a refund whose outcome was unknown (the provider confirmed it later).
func (p *Payments) CompleteRefund(ctx context.Context, refundReference string, status gateway.OperationStatus, providerID *string) (*store.PaymentRefund, error) {
	owner := p.Owner(ctx)
	refund, err := store.FindRefund(p.in(ctx, owner), owner.Key(), refundReference)
	if err != nil {
		return nil, err
	}
	if refund == nil {
		return nil, gateway.ErrNotFound("refund `" + refundReference + "`")
	}
	return p.finishRefund(ctx, owner, refund, status, providerID, nil)
}

func (p *Payments) finishRefund(ctx context.Context, owner gateway.Owner, refund *store.PaymentRefund, status gateway.OperationStatus, providerID *string, raw any) (*store.PaymentRefund, error) {
	sctx := p.in(ctx, owner)
	var stored *store.PaymentRefund
	var out outbox
	err := store.Transaction(sctx, func(ctx context.Context) error {
		out = outbox{}
		current, err := store.Lock(ctx, refund.PaymentTransactionID)
		if err != nil {
			return err
		}
		stored, err = store.FindRefund(ctx, refund.TenantID, refund.RefundReference)
		if err != nil {
			return err
		}
		if stored == nil {
			return gateway.ErrNotFound("refund `" + refund.RefundReference + "`")
		}
		if stored.Status != "pending" {
			return nil
		}
		values := db.Values{}
		if providerID != nil {
			values["provider_id"] = *providerID
		}
		if raw != nil {
			values["raw"] = store.JSONText(raw)
		}
		switch status {
		case gateway.OperationPending:
			if err := store.UpdateRefund(ctx, stored.ID, values); err != nil {
				return err
			}
		case gateway.OperationFailed:
			values["status"] = "failed"
			if err := store.UpdateRefund(ctx, stored.ID, values); err != nil {
				return err
			}
		case gateway.OperationSucceeded:
			values["status"] = "succeeded"
			if err := store.UpdateRefund(ctx, stored.ID, values); err != nil {
				return err
			}
			// The refunded total is the larger of what the provider last reported (which may
			// already include this refund, or refunds made elsewhere) and the refunds egypay
			// recorded as succeeded; never their sum, so a refund an inquiry already counted
			// isn't counted twice.
			refunds, err := store.RefundsOf(ctx, current.ID)
			if err != nil {
				return err
			}
			var recorded int64
			for _, r := range refunds {
				if r.Status == "succeeded" {
					recorded += r.AmountMinor
				}
			}
			refunded := min(max(current.Refunded.Minor, recorded), current.Amount.Minor)
			next := refundStatus(refunded, current.Amount.Minor)
			moves := current.Status.CanTransitionTo(next)
			change := db.Values{"refunded_minor": refunded, "refunded_at": store.Now(ctx)}
			if moves {
				change["status"] = string(next)
			}
			if err := store.Update(ctx, current.ID, change); err != nil {
				return err
			}
			to := current.Status
			if moves {
				to = next
			}
			amount, err := stored.Amount()
			if err != nil {
				return err
			}
			note := fmt.Sprintf("refund %s of %s", stored.RefundReference, amount.Decimal())
			from := current.Status
			history, err := store.RecordEvent(ctx, current.ID, &from, to, store.SourceRefund, nil, &note, raw)
			if err != nil {
				return err
			}
			payment, err := store.FindID(ctx, current.ID)
			if err != nil {
				return err
			}
			if payment == nil {
				return gateway.ErrNotFound(fmt.Sprintf("payment #%d", current.ID))
			}
			reference := stored.RefundReference
			if err := out.statusChanged(ctx, payment, current.Status, store.SourceRefund, &amount, &reference, history); err != nil {
				return err
			}
		}
		stored, err = store.FindRefund(ctx, refund.TenantID, refund.RefundReference)
		if err != nil {
			return err
		}
		if stored == nil {
			return gateway.ErrNotFound("refund `" + refund.RefundReference + "`")
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	p.deliver(sctx, owner, out)
	if stored.Status == "failed" {
		provider := ""
		if payment, err := store.FindID(sctx, stored.PaymentTransactionID); err == nil && payment != nil {
			provider = payment.Provider
		}
		return nil, gateway.ErrProvider(provider, 0, "", fmt.Sprintf("refund `%s` failed", stored.RefundReference))
	}
	return stored, nil
}

func (p *Payments) operate(ctx context.Context, reference string, operation gateway.Operation, allowed []gateway.Status, target gateway.Status, source store.Source,
	call func(ctx context.Context, driver *Driver, payment *store.PaymentTransaction) (*gateway.OperationResult, error)) (*store.PaymentTransaction, error) {
	payment, err := p.FindOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	verb := "cancelled"
	switch operation {
	case gateway.OpVoid:
		verb = "voided"
	case gateway.OpCapture:
		verb = "captured"
	}
	permitted := false
	for _, s := range allowed {
		if s == payment.Status {
			permitted = true
		}
	}
	if !permitted || payment.IsMirror() {
		status := string(payment.Status)
		if payment.IsMirror() {
			status = "a mirror"
		}
		return nil, gateway.ErrInvalidState(payment.Reference, status, verb)
	}
	owner := payment.Owner()
	driver, err := p.DriverFor(ctx, owner, payment.Provider)
	if err != nil {
		return nil, err
	}
	result, err := call(ctx, driver, payment)
	if err != nil {
		return nil, err
	}
	switch result.Status {
	case gateway.OperationSucceeded:
		u := statusUpdate(target, source)
		u.payload = result.Raw
		applied, err := p.apply(ctx, owner, payment.ID, u)
		if err != nil {
			return nil, err
		}
		return applied.payment, nil
	case gateway.OperationPending:
		return payment, nil
	}
	return nil, gateway.ErrProvider(driver.Config().Driver, 0, "", fmt.Sprintf("the provider did not accept the %s request", operation))
}

// Void voids an authorized or paid payment.
func (p *Payments) Void(ctx context.Context, reference string) (*store.PaymentTransaction, error) {
	return p.operate(ctx, reference, gateway.OpVoid, []gateway.Status{gateway.StatusAuthorized, gateway.StatusPaid},
		gateway.StatusVoided, store.SourceVoid,
		func(ctx context.Context, d *Driver, payment *store.PaymentTransaction) (*gateway.OperationResult, error) {
			return d.Void(ctx, payment.PaymentRef())
		})
}

// Capture captures an authorized payment (amount nil: all of it).
func (p *Payments) Capture(ctx context.Context, reference string, amount *gateway.Money) (*store.PaymentTransaction, error) {
	return p.operate(ctx, reference, gateway.OpCapture, []gateway.Status{gateway.StatusAuthorized},
		gateway.StatusPaid, store.SourceCapture,
		func(ctx context.Context, d *Driver, payment *store.PaymentTransaction) (*gateway.OperationResult, error) {
			captured := payment.Amount
			if amount != nil {
				captured = *amount
			}
			return d.Capture(ctx, payment.PaymentRef(), captured)
		})
}

// Cancel cancels an open payment.
func (p *Payments) Cancel(ctx context.Context, reference string) (*store.PaymentTransaction, error) {
	return p.operate(ctx, reference, gateway.OpCancel, []gateway.Status{gateway.StatusPending, gateway.StatusRequiresAction},
		gateway.StatusCancelled, store.SourceCancel,
		func(ctx context.Context, d *Driver, payment *store.PaymentTransaction) (*gateway.OperationResult, error) {
			return d.Cancel(ctx, payment.PaymentRef())
		})
}

// Mark moves a payment to status by hand (a payment taken at a branch…), with a note in its
// history. Only forward moves are allowed.
func (p *Payments) Mark(ctx context.Context, reference string, status gateway.Status, note string) (*store.PaymentTransaction, error) {
	payment, err := p.FindOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	if payment.IsMirror() {
		return nil, gateway.ErrInvalidState(payment.Reference, "a mirror", "marked here (mark the collecting payment)")
	}
	if !payment.Status.CanTransitionTo(status) {
		return nil, gateway.ErrInvalidState(payment.Reference, string(payment.Status), "marked "+string(status))
	}
	u := statusUpdate(status, store.SourceManual)
	u.note = &note
	result, err := p.apply(ctx, payment.Owner(), payment.ID, u)
	if err != nil {
		return nil, err
	}
	return result.payment, nil
}

// Reconcile inquires open payments untouched for olderThan (at most limit, oldest first, no
// older than the configured maximum age), then delivers events whose delivery failed earlier.
func (p *Payments) Reconcile(ctx context.Context, olderThan time.Duration, limit int) (*ReconcileReport, error) {
	owner := p.Owner(ctx)
	sctx := p.in(ctx, owner)
	now := store.Now(ctx)
	before := now.Add(-olderThan)
	maxAge := min(p.e.config.ReconcileMaxAgeDays, 36_500)
	notBefore := now.Add(-time.Duration(maxAge) * 24 * time.Hour)
	tenant := owner.Key()
	open, err := store.StaleOpen(sctx, before, notBefore, limit, &tenant)
	if err != nil {
		return nil, err
	}
	report := &ReconcileReport{}
	for _, payment := range open {
		report.Checked++
		result, err := p.syncPayment(ctx, payment)
		if err != nil {
			if touchErr := store.Touch(sctx, payment.ID); touchErr != nil {
				return nil, touchErr
			}
			report.Failed = append(report.Failed, ReconcileFailure{Reference: payment.Reference, Error: err.Error()})
			continue
		}
		if result.changed {
			report.Changed++
		} else if err := store.Touch(sctx, payment.ID); err != nil {
			return nil, err
		}
	}
	// Events whose delivery failed earlier.
	if _, _, err := p.DeliverOutbox(ctx, time.Minute, limit); err != nil {
		return nil, err
	}
	return report, nil
}

func amountProblem(current *store.PaymentTransaction, u *update, settles bool) string {
	if !settles {
		return ""
	}
	checked := u.source == store.SourceWebhook || u.source == store.SourceInquiry || u.source == store.SourceCheckout
	if u.amount == nil {
		if checked {
			return fmt.Sprintf("amount missing: the provider reported %s without an amount", u.status)
		}
		return ""
	}
	ok := u.amount.Currency == current.Amount.Currency
	if ok {
		if u.policy == gateway.AmountAtLeast {
			ok = u.amount.Minor >= current.Amount.Minor
		} else {
			ok = u.amount.Minor == current.Amount.Minor
		}
	}
	if ok {
		return ""
	}
	atLeast := ""
	if u.policy == gateway.AmountAtLeast {
		atLeast = "at least "
	}
	return fmt.Sprintf("amount mismatch: expected %s%s %s, provider reported %s %s as %s",
		atLeast, current.Amount.Decimal(), current.Amount.Currency, u.amount.Decimal(), u.amount.Currency, u.status)
}

// applyLocked applies an update to the payment under its row lock: the forward-only status
// machine, the amount check, refund totals, timestamps, history and outbox rows.
func applyLocked(ctx context.Context, id int64, u update) (applied, outbox, error) {
	out := outbox{}
	current, err := store.Lock(ctx, id)
	if err != nil {
		return applied{}, out, err
	}
	reload := func() (*store.PaymentTransaction, error) {
		payment, err := store.FindID(ctx, id)
		if err != nil {
			return nil, err
		}
		if payment == nil {
			return nil, gateway.ErrNotFound(fmt.Sprintf("payment #%d", id))
		}
		return payment, nil
	}
	from := current.Status

	// Settling needs the provider's amount and currency to match the stored ones. A webhook or
	// inquiry that reports a payment without an amount settles nothing either.
	settles := (u.status == gateway.StatusPaid || u.status == gateway.StatusAuthorized) && current.Status.CanTransitionTo(u.status)
	if note := amountProblem(current, &u, settles); note != "" {
		if err := store.Update(ctx, id, db.Values{"last_error": note}); err != nil {
			return applied{}, out, err
		}
		history, err := store.RecordEvent(ctx, id, &from, current.Status, u.source, u.rawStatus, &note, u.payload)
		if err != nil {
			return applied{}, out, err
		}
		payment, err := reload()
		if err != nil {
			return applied{}, out, err
		}
		if err := out.mismatch(ctx, payment, &u, history); err != nil {
			return applied{}, out, err
		}
		return applied{payment: payment, mismatch: true}, out, nil
	}

	values := db.Values{}
	touched := false
	if current.ProviderReference == nil && u.providerReference != nil && *u.providerReference != "" {
		values["provider_reference"] = *u.providerReference
		touched = true
	}
	if u.transactionID != nil && *u.transactionID != "" &&
		(current.TransactionID == nil || *current.TransactionID != *u.transactionID) &&
		(current.TransactionID == nil || ((u.status == gateway.StatusPaid || u.status == gateway.StatusAuthorized) && !current.Status.IsPaid())) {
		values["transaction_id"] = *u.transactionID
		touched = true
	}

	// Refund totals reported by the provider (refunds made outside egypay, or inquiries).
	target := u.status
	refunded := current.Refunded.Minor
	if u.refunded != nil && u.refunded.Currency == current.Amount.Currency && u.refunded.Minor > current.Refunded.Minor {
		refunded = min(u.refunded.Minor, current.Amount.Minor)
	} else if u.status == gateway.StatusRefunded {
		if current.Refunded.Minor == 0 {
			// Refunded outside egypay with no total reported: the provider says all of it.
			refunded = current.Amount.Minor
		} else {
			// Some providers flag any refund as "refunded". With refunds egypay already recorded
			// and no total reported, the stored total stands.
			target = refundStatus(current.Refunded.Minor, current.Amount.Minor)
		}
	}
	refundDelta := refunded - current.Refunded.Minor
	refundProgress := refundDelta > 0 && (current.Status.IsPaid() || u.status.IsPaid())
	if refundProgress {
		target = refundStatus(refunded, current.Amount.Minor)
		values["refunded_minor"] = refunded
		values["refunded_at"] = store.Now(ctx)
		touched = true
	}

	transition := current.Status.CanTransitionTo(target)
	review := ""
	if transition {
		values["status"] = string(target)
		if column := timestampColumn(target); column != "" && column != "refunded_at" {
			values[column] = store.Now(ctx)
		}
		if u.method != nil {
			values["method"] = store.JSONText(u.method)
		}
		if settles && u.amount != nil {
			values["paid_minor"] = u.amount.Minor
		}
		if target == gateway.StatusPaid && (current.Status == gateway.StatusFailed || current.Status == gateway.StatusExpired || current.Status == gateway.StatusCancelled) {
			review = fmt.Sprintf("paid after it was %s: the customer may have paid twice", current.Status)
		}
		touched = true
	}
	if (transition || touched) && u.rawStatus != nil {
		values["raw_status"] = *u.rawStatus
	}
	if touched {
		ok, err := store.UpdateIfStatus(ctx, id, current.Status, values)
		if err != nil {
			return applied{}, out, err
		}
		if !ok {
			// Another writer changed the status between the read and this write: the change it
			// made stands, this report is a no-op.
			payment, err := reload()
			if err != nil {
				return applied{}, out, err
			}
			return applied{payment: payment}, out, nil
		}
	}

	// What the provider reports about the payer and the settlement, kept once.
	extra := db.Values{}
	if current.PayerCountry == nil && u.payerCountry != nil {
		if country := normalizeCountry(*u.payerCountry); country != "" {
			extra["payer_country"] = country
		}
	}
	if current.Settled == nil && u.settled != nil {
		extra["settled_minor"] = u.settled.Minor
		extra["settled_currency"] = string(u.settled.Currency)
	}
	if current.CustomerPaid == nil && u.customerPaid != nil {
		extra["customer_paid_minor"] = u.customerPaid.Minor
		extra["customer_paid_currency"] = string(u.customerPaid.Currency)
	}
	if len(extra) > 0 {
		if err := store.Update(ctx, id, extra); err != nil {
			return applied{}, out, err
		}
	}
	if review, err = intentReview(ctx, current, &u, transition, target, review); err != nil {
		return applied{}, out, err
	}
	if review != "" {
		if err := store.FlagReview(ctx, id, review); err != nil {
			return applied{}, out, err
		}
	}

	var history int64
	recorded := false
	if transition || refundProgress {
		to := current.Status
		if transition {
			to = target
		}
		var note *string
		switch {
		case u.note != nil && review != "":
			n := *u.note + "; " + review
			note = &n
		case u.note != nil:
			note = u.note
		case review != "":
			note = &review
		}
		history, err = store.RecordEvent(ctx, id, &from, to, u.source, u.rawStatus, note, u.payload)
		if err != nil {
			return applied{}, out, err
		}
		recorded = true
	}
	payment, err := reload()
	if err != nil {
		return applied{}, out, err
	}
	if recorded {
		var amount *gateway.Money
		if refundDelta > 0 {
			m := gateway.NewMoney(refundDelta, current.Amount.Currency)
			amount = &m
		}
		if err := out.statusChanged(ctx, payment, current.Status, u.source, amount, nil, history); err != nil {
			return applied{}, out, err
		}
		if review != "" {
			if err := out.review(ctx, payment, review, history); err != nil {
				return applied{}, out, err
			}
		}
	} else if review != "" {
		// Flagged without a status change (the payer's country arrived after the settlement):
		// the history records why, and the review event is announced.
		history, err = store.RecordEvent(ctx, id, &from, current.Status, u.source, u.rawStatus, &review, u.payload)
		if err != nil {
			return applied{}, out, err
		}
		if err := out.review(ctx, payment, review, history); err != nil {
			return applied{}, out, err
		}
	}
	return applied{payment: payment, changed: transition}, out, nil
}

// normalizeCountry is an ISO 3166-1 alpha-2 code upper-cased ("" when it isn't one).
func normalizeCountry(value string) string {
	code := strings.ToUpper(strings.TrimSpace(value))
	if len(code) != 2 || code[0] < 'A' || code[0] > 'Z' || code[1] < 'A' || code[1] > 'Z' {
		return ""
	}
	return code
}
