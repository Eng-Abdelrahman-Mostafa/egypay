package egypay

import (
	"context"

	laravel "go.laravel.com"

	"encoding/json"
	"strconv"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// A webhook receipt claimed this long ago by a worker that never finished is claimed again.
const receiptStaleSeconds = 300

// WebhookOutcomeKind is what happened to a webhook.
type WebhookOutcomeKind string

// The webhook outcomes.
const (
	WebhookProcessed      WebhookOutcomeKind = "processed"
	WebhookAmountMismatch WebhookOutcomeKind = "amount_mismatch"
	WebhookQueued         WebhookOutcomeKind = "queued"
	WebhookDuplicate      WebhookOutcomeKind = "duplicate"
	WebhookIgnored        WebhookOutcomeKind = "ignored"
	WebhookRejectedKind   WebhookOutcomeKind = "rejected"
	WebhookFailed         WebhookOutcomeKind = "failed"
)

// WebhookOutcome is what happened to a webhook: its kind, the payment's reference (processed,
// amount mismatch) or a reason (ignored, rejected, failed).
type WebhookOutcome struct {
	Kind      WebhookOutcomeKind
	Reference string
	Reason    string
}

// WebhookResponse is the HTTP answer to a webhook and what happened to it.
type WebhookResponse struct {
	Status      int
	ContentType string
	Body        string
	Outcome     WebhookOutcome
}

// ProcessWebhook is the queued processing of a stored webhook receipt.
type ProcessWebhook struct {
	ReceiptID int64  `json:"receipt_id"`
	TenantID  string `json:"tenant_id"`
}

// JobDispatcher queues webhook processing (EGYPAY_WEBHOOK_QUEUE); the worker calls
// [Payments.ProcessReceipt] in the job's tenant.
type JobDispatcher interface {
	DispatchWebhook(ctx context.Context, job ProcessWebhook, queue string) error
}

// Handle runs the job with the application's egypay (registered by [Package]).
func (j ProcessWebhook) Handle(ctx context.Context) error {
	return j.Run(ctx, laravel.ServicesOf[*Egypay](ctx))
}

// Run processes the receipt with e.
func (j ProcessWebhook) Run(ctx context.Context, e *Egypay) error {
	_, err := e.Payments().Scope(scopeOfOwner(gateway.Owner(j.TenantID))).ProcessReceipt(WithTenant(ctx, j.TenantID), j.ReceiptID)
	return err
}

func scopeOfOwner(owner gateway.Owner) Scope {
	if owner.IsCentral() {
		return ScopeCentral
	}
	return TenantScope(owner.Key())
}

func rejectReason(err error) string {
	ge := gateway.AsError(err)
	if ge == nil {
		return err.Error()
	}
	switch ge.Code {
	case gateway.CodeUnknownDriver:
		return "unknown payment driver"
	case gateway.CodeNotConfigured:
		return "payment driver not configured"
	case gateway.CodeMissingSignature:
		return "missing signature"
	case gateway.CodeInvalidSignature:
		return "invalid signature"
	case gateway.CodeStaleCallback:
		return "stale callback"
	}
	return ge.Error()
}

func webhookStatus(err error) int {
	if ge := gateway.AsError(err); ge != nil {
		return ge.WebhookStatus()
	}
	return 500
}

func errorBody(reason string) string {
	body, _ := json.Marshal(map[string]string{"error": reason})
	return string(body)
}

func (p *Payments) reject(ctx context.Context, provider string, owner gateway.Owner, err error) WebhookResponse {
	status := webhookStatus(err)
	reason := rejectReason(err)
	p.e.log().WarnContext(ctx, "egypay webhook rejected", "provider", provider, "tenant", owner.Key(), "status", status, "reason", reason)
	p.e.dispatchLogged(WithTenant(ctx, owner.Key()), WebhookRejected{Provider: provider, TenantID: owner.Key(), Reason: reason, Status: status})
	return WebhookResponse{Status: status, ContentType: "application/json", Body: errorBody(reason),
		Outcome: WebhookOutcome{Kind: WebhookRejectedKind, Reason: reason}}
}

// HandleWebhook verifies a webhook for provider, stores it once and applies it. The signature
// is checked before anything is looked up or stored.
func (p *Payments) HandleWebhook(ctx context.Context, provider string, request *gateway.IncomingRequest) WebhookResponse {
	owner := p.Owner(ctx)
	ack, event, err := p.verify(ctx, owner, provider, request)
	if err != nil {
		return p.reject(ctx, provider, owner, err)
	}
	return p.receive(ctx, owner, provider, "route", ack, event)
}

// HandleAnyWebhook accepts a webhook on the shared callback URL: the one gateway whose signature
// verifies it (of EGYPAY_CALLBACK_GATEWAYS, or every configured gateway) takes it.
func (p *Payments) HandleAnyWebhook(ctx context.Context, request *gateway.IncomingRequest) WebhookResponse {
	owner := p.Owner(ctx)
	candidates := p.e.config.CallbackGateways
	if len(candidates) == 0 {
		candidates = p.e.config.DriverNames()
	}
	type found struct {
		name  string
		ack   gateway.WebhookAck
		event *gateway.WebhookEvent
	}
	var verified []found
	for _, name := range candidates {
		// The header pre-filter only skips work; acceptance still needs a verified signature.
		driver, err := p.DriverFor(ctx, owner, name)
		if err != nil || !driver.ClaimsWebhook(request) {
			continue
		}
		if ack, event, err := p.verify(ctx, owner, name, request); err == nil {
			verified = append(verified, found{name, ack, event})
		}
	}
	if len(verified) != 1 {
		driver := "no gateway"
		if len(verified) > 1 {
			driver = "several gateways (ambiguous)"
		}
		return p.reject(ctx, "", owner, gateway.ErrInvalidSignature(driver))
	}
	return p.receive(ctx, owner, verified[0].name, "callback", verified[0].ack, verified[0].event)
}

func (p *Payments) verify(ctx context.Context, owner gateway.Owner, provider string, request *gateway.IncomingRequest) (gateway.WebhookAck, *gateway.WebhookEvent, error) {
	driver, err := p.DriverFor(ctx, owner, provider)
	if err != nil {
		return gateway.WebhookAck{}, nil, err
	}
	event, err := driver.VerifyWebhook(ctx, request)
	if err != nil {
		return gateway.WebhookAck{}, nil, err
	}
	tolerance := driver.WebhookTolerance(p.e.config.Webhook.Tolerance)
	if tolerance > 0 && event.SignedAt != nil {
		now := gateway.Now(ctx).Unix()
		diff := now - *event.SignedAt
		if diff < 0 {
			diff = -diff
		}
		if uint64(diff) > tolerance {
			return gateway.WebhookAck{}, nil, gateway.ErrStaleCallback(driver.Config().Driver)
		}
	}
	return driver.WebhookAck(), event, nil
}

func (p *Payments) receive(ctx context.Context, owner gateway.Owner, provider, format string, ack gateway.WebhookAck, event *gateway.WebhookEvent) WebhookResponse {
	respond := func(outcome WebhookOutcome) WebhookResponse {
		return WebhookResponse{Status: ack.Status, ContentType: ack.ContentType, Body: ack.Body, Outcome: outcome}
	}
	failed := func(err error) WebhookResponse {
		return WebhookResponse{Status: 500, ContentType: "application/json", Body: `{"error":"processing failed"}`,
			Outcome: WebhookOutcome{Kind: WebhookFailed, Reason: err.Error()}}
	}
	tenant := owner.Key()
	sctx := p.in(ctx, owner)
	fresh, err := store.InsertReceipt(sctx, tenant, provider, event, format)
	if err != nil {
		p.e.log().ErrorContext(ctx, "egypay could not store a webhook receipt", "provider", provider, "error", err)
		return failed(err)
	}
	receipt, err := store.FindReceipt(sctx, tenant, provider, event.EventKey)
	if err == nil && receipt == nil {
		err = gateway.ErrNotFound("webhook receipt")
	}
	if err != nil {
		p.e.log().ErrorContext(ctx, "egypay could not store a webhook receipt", "provider", provider, "error", err)
		return failed(err)
	}
	p.e.dispatchLogged(WithTenant(ctx, tenant), WebhookReceived{Provider: provider, TenantID: tenant, Event: event, Duplicate: !fresh})

	if !fresh && (receipt.Status == "processed" || receipt.Status == "ignored") {
		return respond(WebhookOutcome{Kind: WebhookDuplicate})
	}
	config := p.e.config
	if config.Webhook.Queue {
		_, _, _, _, queue, _ := p.e.snapshot()
		if queue != nil {
			// A repeat of an unprocessed event queues again: the job's claim lets one run.
			if err := queue.DispatchWebhook(ctx, ProcessWebhook{ReceiptID: receipt.ID, TenantID: tenant}, config.Webhook.QueueName); err != nil {
				return failed(err)
			}
			return respond(WebhookOutcome{Kind: WebhookQueued})
		}
	}
	outcome, err := p.process(ctx, receipt)
	if err != nil {
		return failed(err)
	}
	return respond(outcome)
}

// ProcessReceipt processes a stored webhook receipt (the queued job's work).
func (p *Payments) ProcessReceipt(ctx context.Context, id int64) (WebhookOutcome, error) {
	owner := p.Owner(ctx)
	receipt, err := store.FindReceiptID(p.in(ctx, owner), id)
	if err != nil {
		return WebhookOutcome{}, err
	}
	if receipt == nil {
		return WebhookOutcome{}, gateway.ErrNotFound("webhook receipt #" + itoa(id))
	}
	if receipt.Status == "processed" || receipt.Status == "ignored" {
		return WebhookOutcome{Kind: WebhookDuplicate}, nil
	}
	return p.process(ctx, receipt)
}

func (p *Payments) process(ctx context.Context, receipt *store.WebhookReceipt) (WebhookOutcome, error) {
	owner := gateway.Owner(receipt.TenantID)
	sctx := p.in(ctx, owner)
	claimed, err := store.ClaimReceipt(sctx, receipt.ID, receiptStaleSeconds)
	if err != nil {
		return WebhookOutcome{}, err
	}
	if !claimed {
		// Another delivery (or worker) is processing it, or already did.
		return WebhookOutcome{Kind: WebhookDuplicate}, nil
	}
	outcome, err := p.processInner(ctx, owner, receipt)
	var markErr error
	switch {
	case err != nil:
		p.e.log().ErrorContext(ctx, "egypay webhook processing failed", "provider", receipt.Provider, "receipt", receipt.ID, "error", err)
		message := err.Error()
		markErr = store.MarkReceipt(sctx, receipt.ID, "failed", nil, &message)
	case outcome.Kind == WebhookProcessed:
		markErr = store.MarkReceipt(sctx, receipt.ID, "processed", &outcome.Reference, nil)
	case outcome.Kind == WebhookAmountMismatch:
		note := "amount mismatch"
		markErr = store.MarkReceipt(sctx, receipt.ID, "processed", &outcome.Reference, &note)
	case outcome.Kind == WebhookIgnored:
		markErr = store.MarkReceipt(sctx, receipt.ID, "ignored", nil, &outcome.Reason)
	}
	if markErr != nil {
		return WebhookOutcome{}, markErr
	}
	return outcome, err
}

func (p *Payments) processInner(ctx context.Context, owner gateway.Owner, receipt *store.WebhookReceipt) (WebhookOutcome, error) {
	event, err := receipt.WebhookEvent()
	if err != nil {
		return WebhookOutcome{}, err
	}
	sctx := p.in(ctx, owner)
	payment, err := store.FindForProvider(sctx, receipt.TenantID, receipt.Provider, event.Reference, event.ProviderReference, event.TransactionID)
	if err != nil {
		return WebhookOutcome{}, err
	}
	if payment == nil {
		return WebhookOutcome{Kind: WebhookIgnored, Reason: "no payment of this owner and provider matches the webhook"}, nil
	}
	if event.Kind == gateway.WebhookDispute {
		return p.dispute(ctx, owner, payment, event)
	}
	driver, err := p.DriverFor(ctx, owner, receipt.Provider)
	if err != nil {
		return WebhookOutcome{}, err
	}
	caps := driver.Capabilities()
	// A refund or void event carries the refund's amount, not the payment's totals: when the
	// provider can be asked, its inquiry settles the totals instead. An event that asks for the
	// merchant's completion call goes through the inquiry, which completes it once.
	trustPayload := caps.SignatureCoversOutcome && event.Completion == nil &&
		(event.Kind == gateway.WebhookPayment || !caps.Supports(gateway.OpInquire))
	var result applied
	if trustPayload {
		u := fromWebhook(event)
		u.policy = driver.Config().AmountPolicy()
		result, err = p.apply(ctx, owner, payment.ID, u)
		if err == nil {
			// A paid payment that asked to save the card, on a webhook without a card: the
			// driver's inquiry is where it finds the card (best effort).
			p.lookUpCard(ctx, owner, event, driver, result)
		}
	} else {
		// The signature proves who sent it, not what happened: ask the provider, with the ids the
		// (verified) callback carries.
		payment, err = p.rememberIDs(ctx, payment, event.ProviderReference, event.TransactionID)
		if err != nil {
			return WebhookOutcome{}, err
		}
		result, err = p.syncPayment(ctx, payment)
	}
	if err != nil {
		return WebhookOutcome{}, err
	}
	if result.mismatch {
		return WebhookOutcome{Kind: WebhookAmountMismatch, Reference: result.payment.Reference}, nil
	}
	return WebhookOutcome{Kind: WebhookProcessed, Reference: result.payment.Reference}, nil
}

func (p *Payments) dispute(ctx context.Context, owner gateway.Owner, payment *store.PaymentTransaction, event *gateway.WebhookEvent) (WebhookOutcome, error) {
	if event.Dispute == nil {
		return WebhookOutcome{Kind: WebhookIgnored, Reason: "a dispute event without a dispute"}, nil
	}
	dispute := *event.Dispute
	note := "dispute " + dispute.ID + " " + dispute.State
	raw := event.RawStatus
	sctx := p.in(ctx, owner)
	status := payment.Status
	err := store.Transaction(sctx, func(ctx context.Context) error {
		if _, err := store.RecordEvent(ctx, payment.ID, &status, status, store.SourceWebhook, &raw, &note, event.Raw); err != nil {
			return err
		}
		return store.FlagReview(ctx, payment.ID, "dispute: "+dispute.ID+" ("+dispute.State+")")
	})
	if err != nil {
		return WebhookOutcome{}, err
	}
	updated, err := store.FindID(sctx, payment.ID)
	if err != nil || updated == nil {
		updated = payment
	}
	p.e.dispatchLogged(WithTenant(ctx, owner.Key()), PaymentDisputed{Payment: updated, Dispute: dispute, Amount: event.Amount})
	return WebhookOutcome{Kind: WebhookProcessed, Reference: payment.Reference}, nil
}

// RetryWebhooks processes again the owner's receipts whose processing failed (last tried more
// than olderThan ago, at most limit, fewer than maxAttempts tries); it returns how many it tried
// and how many succeeded.
func (p *Payments) RetryWebhooks(ctx context.Context, olderThan time.Duration, limit int, maxAttempts int64) (tried, succeeded int, err error) {
	owner := p.Owner(ctx)
	before := store.Now(ctx).Add(-olderThan)
	receipts, err := store.RetryableReceipts(p.in(ctx, owner), owner.Key(), before, limit, maxAttempts)
	if err != nil {
		return 0, 0, err
	}
	for i := range receipts {
		if _, err := p.process(ctx, &receipts[i]); err == nil {
			succeeded++
		}
	}
	return len(receipts), succeeded, nil
}

func itoa(n int64) string { return strconv.FormatInt(n, 10) }
