package egypay

// Payouts: sending money out (a seller's earnings, a refund to a wallet).
//
// PayoutGateway is the driver interface; FakePayouts is the only built-in driver. No Egyptian
// gateway publishes a payout API whose request and callback signatures can be verified against
// official code, so egypay ships no real payout driver yet: implement the interface for your
// provider and register it with [Egypay.ExtendPayouts].
//
// [Payouts] stores every payout (payment_payouts) under an idempotency key before calling the
// provider, so a retried request never pays twice, and keeps the destination encrypted with the
// application key.

import (
	"context"
	"fmt"
	"maps"
	"sync"
	"time"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// PayoutRequest is where a payout goes.
type PayoutRequest struct {
	// Amount is the amount.
	Amount gateway.Money `json:"amount"`
	// Method is wallet, bank, card, instapay, … (the driver decides what it accepts).
	Method string `json:"method"`
	// Destination is the recipient's account: wallet number, IBAN, card token. Stored encrypted.
	Destination string `json:"destination"`
	// RecipientName is the recipient's name.
	RecipientName *string `json:"recipient_name"`
	// IdempotencyKey is your idempotency key: the same key returns the first payout.
	IdempotencyKey string `json:"idempotency_key"`
	// Options are driver-specific fields (bank code, …).
	Options map[string]any `json:"options"`
}

// NewPayoutRequest is a payout of amount by method to destination, idempotent on key.
func NewPayoutRequest(amount gateway.Money, method, destination, key string) *PayoutRequest {
	return &PayoutRequest{Amount: amount, Method: method, Destination: destination, IdempotencyKey: key, Options: map[string]any{}}
}

// WithRecipientName sets the recipient's name.
func (r *PayoutRequest) WithRecipientName(name string) *PayoutRequest {
	r.RecipientName = &name
	return r
}

// String masks the destination.
func (r PayoutRequest) String() string {
	return fmt.Sprintf("PayoutRequest{amount: %s, method: %s, destination: %s, idempotency_key: %s}",
		r.Amount, r.Method, destinationHint(r.Destination), r.IdempotencyKey)
}

// GoString masks the destination.
func (r PayoutRequest) GoString() string { return r.String() }

// PayoutStatus is a payout's state at the provider.
type PayoutStatus string

// The payout statuses.
const (
	// PayoutPending is accepted, not finished.
	PayoutPending PayoutStatus = "pending"
	// PayoutSucceeded means the money arrived.
	PayoutSucceeded PayoutStatus = "succeeded"
	// PayoutFailed is refused or reversed.
	PayoutFailed PayoutStatus = "failed"
)

// ParsePayoutStatus reads a stored status (anything unknown is pending).
func ParsePayoutStatus(value string) PayoutStatus {
	switch value {
	case "succeeded":
		return PayoutSucceeded
	case "failed":
		return PayoutFailed
	}
	return PayoutPending
}

// PayoutResult is what a payout driver reports.
type PayoutResult struct {
	Status PayoutStatus
	// ProviderReference is the provider's id for the transfer.
	ProviderReference *string
	// Raw is the provider's answer, redacted.
	Raw any
}

// PayoutGateway is a payout provider.
type PayoutGateway interface {
	// Name is the driver name.
	Name() string
	// Send sends money. reference is egypay's unique reference for this payout (send it as the
	// provider's merchant transfer id so a retry is recognised).
	Send(ctx context.Context, config *gateway.DriverConfig, reference string, request *PayoutRequest) (*PayoutResult, error)
	// Status asks the provider for a payout's state.
	Status(ctx context.Context, config *gateway.DriverConfig, reference string, providerReference *string) (*PayoutResult, error)
}

// SentPayout is a payout FakePayouts sent.
type SentPayout struct {
	Reference string
	Request   PayoutRequest
}

// FakePayouts is an in-memory payout driver for tests. Copies share state.
type FakePayouts struct {
	mu       *sync.Mutex
	sent     *[]SentPayout
	statuses map[string]PayoutStatus
	failNext *error
}

// NewFakePayouts is a fresh fake.
func NewFakePayouts() *FakePayouts {
	var err error
	return &FakePayouts{mu: &sync.Mutex{}, sent: &[]SentPayout{}, statuses: map[string]PayoutStatus{}, failNext: &err}
}

// FailNext makes the next call fail with err.
func (f *FakePayouts) FailNext(err error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	*f.failNext = err
}

// SetStatus makes status checks (and sends) of reference report status.
func (f *FakePayouts) SetStatus(reference string, status PayoutStatus) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.statuses[reference] = status
}

// Sent are the payouts sent.
func (f *FakePayouts) Sent() []SentPayout {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]SentPayout(nil), *f.sent...)
}

// Name implements PayoutGateway.
func (*FakePayouts) Name() string { return "fake" }

func (f *FakePayouts) take() error {
	err := *f.failNext
	*f.failNext = nil
	return err
}

func (f *FakePayouts) status(reference string) PayoutStatus {
	if s, ok := f.statuses[reference]; ok {
		return s
	}
	return PayoutPending
}

// Send implements PayoutGateway.
func (f *FakePayouts) Send(_ context.Context, _ *gateway.DriverConfig, reference string, request *PayoutRequest) (*PayoutResult, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if err := f.take(); err != nil {
		return nil, err
	}
	copied := *request
	copied.Options = maps.Clone(request.Options)
	*f.sent = append(*f.sent, SentPayout{Reference: reference, Request: copied})
	status := f.status(reference)
	id := "fake_payout_" + reference
	return &PayoutResult{Status: status, ProviderReference: &id, Raw: map[string]any{"status": string(status)}}, nil
}

// Status implements PayoutGateway.
func (f *FakePayouts) Status(_ context.Context, _ *gateway.DriverConfig, reference string, _ *string) (*PayoutResult, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if err := f.take(); err != nil {
		return nil, err
	}
	return &PayoutResult{Status: f.status(reference)}, nil
}

func builtInPayouts() []PayoutGateway { return []PayoutGateway{NewFakePayouts()} }

// ExtendPayouts adds (or replaces) a payout driver under its name.
func (e *Egypay) ExtendPayouts(g PayoutGateway) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.extrasLocked().payouts[g.Name()] = g
	return e
}

// PayoutGateway is the payout driver named driver.
func (e *Egypay) PayoutGateway(driver string) (PayoutGateway, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	g, ok := e.extrasLocked().payouts[driver]
	if !ok {
		return nil, gateway.ErrUnknownDriver(driver)
	}
	return g, nil
}

// Payout is a stored payout (a payment_payouts row). The destination is never serialized.
type Payout struct {
	// ID is the row id.
	ID int64 `db:"id" json:"id"`
	// TenantID is the owner ("" for central).
	TenantID string `db:"tenant_id" json:"tenant_id"`
	// Provider is the gateway config name.
	Provider string `db:"provider" json:"provider"`
	// Reference is egypay's reference (po_…).
	Reference string `db:"reference" json:"reference"`
	// IdempotencyKey is your idempotency key.
	IdempotencyKey string `db:"idempotency_key" json:"idempotency_key"`
	// AmountMinor is the amount in minor units.
	AmountMinor int64 `db:"amount_minor" json:"amount_minor"`
	// Currency is the currency code.
	Currency string `db:"currency" json:"currency"`
	// Method is the method.
	Method string `db:"method" json:"method"`
	// Destination is the destination, encrypted.
	Destination string `db:"destination" json:"-"`
	// DestinationHint is a masked destination for display (…1234).
	DestinationHint *string `db:"destination_hint" json:"destination_hint"`
	// Status is pending, succeeded or failed.
	Status string `db:"status" json:"status"`
	// ProviderReference is the provider's id.
	ProviderReference *string `db:"provider_reference" json:"provider_reference"`
	// Raw is the provider's answer.
	Raw *string `db:"raw" json:"raw"`
	// LastError is the last error.
	LastError *string `db:"last_error" json:"last_error"`
	// CompletedAt is when it finished.
	CompletedAt *time.Time `db:"completed_at" json:"completed_at"`
	// CreatedAt is when it was created.
	CreatedAt *time.Time `db:"created_at" json:"created_at"`
	// UpdatedAt is when it last changed.
	UpdatedAt *time.Time `db:"updated_at" json:"updated_at"`
}

// GoString keeps the encrypted destination out of %#v.
func (p Payout) GoString() string {
	return fmt.Sprintf("Payout{reference: %s, status: %s, destination: [redacted]}", p.Reference, p.Status)
}

// Amount is the payout's amount.
func (p *Payout) Amount() (gateway.Money, error) {
	c, err := gateway.ParseCurrency(p.Currency)
	if err != nil {
		return gateway.Money{}, err
	}
	return gateway.NewMoney(p.AmountMinor, c), nil
}

// PayoutStatus is the payout's status.
func (p *Payout) PayoutStatus() PayoutStatus { return ParsePayoutStatus(p.Status) }

// destinationHint is the destination's last four characters after an ellipsis.
func destinationHint(destination string) string {
	chars := []rune(destination)
	return "…" + string(chars[max(len(chars)-4, 0):])
}

// Payouts are stored, idempotent payouts for one scope.
type Payouts struct {
	payments *Payments
}

// Payouts is the payout service for this scope.
func (p *Payments) Payouts() *Payouts { return &Payouts{payments: p} }

func (s *Payouts) findBy(ctx context.Context, owner gateway.Owner, column, value string) (*Payout, error) {
	row, err := db.Table(store.Payouts).WhereEq("tenant_id", owner.Key()).WhereEq(column, value).
		First[Payout](s.payments.in(ctx, owner))
	if err != nil {
		if db.IsNotFound(err) {
			return nil, nil
		}
		return nil, store.Wrap(err)
	}
	return &row, nil
}

// Find is the payout with an egypay reference (nil when there is none).
func (s *Payouts) Find(ctx context.Context, reference string) (*Payout, error) {
	return s.findBy(ctx, s.payments.Owner(ctx), "reference", reference)
}

func (s *Payouts) findOrFail(ctx context.Context, reference string) (*Payout, error) {
	payout, err := s.Find(ctx, reference)
	if err != nil {
		return nil, err
	}
	if payout == nil {
		return nil, gateway.ErrNotFound("payout `" + reference + "`")
	}
	return payout, nil
}

// Send sends a payout through provider. The same idempotency key returns the first payout
// without calling the provider again (a different amount, currency or destination is
// idempotency_conflict). A provider error that leaves the outcome unknown keeps the payout
// pending for [Payouts.Sync] (and is returned); a clear refusal marks it failed.
func (s *Payouts) Send(ctx context.Context, provider string, request *PayoutRequest) (*Payout, error) {
	if request.Amount.Minor <= 0 {
		return nil, gateway.ErrInvalidRequest("a payout must be positive")
	}
	if request.IdempotencyKey == "" || request.Destination == "" {
		return nil, gateway.ErrInvalidRequest("a payout needs a destination and an idempotency key")
	}
	p := s.payments
	owner := p.Owner(ctx)
	driver, err := p.DriverFor(ctx, owner, provider)
	if err != nil {
		return nil, err
	}
	config := driver.Config()
	g, err := p.e.PayoutGateway(config.Driver)
	if err != nil {
		return nil, err
	}
	crypt, err := p.e.Encrypter()
	if err != nil {
		return nil, err
	}

	conflict := func(existing *Payout) (*Payout, error) {
		same, err := crypt.DecryptString(existing.Destination)
		if existing.AmountMinor != request.Amount.Minor || existing.Currency != string(request.Amount.Currency) ||
			err != nil || same != request.Destination {
			return nil, gateway.ErrIdempotencyConflict(request.IdempotencyKey)
		}
		return existing, nil
	}
	existing, err := s.findBy(ctx, owner, "idempotency_key", request.IdempotencyKey)
	if err != nil {
		return nil, err
	}
	if existing != nil {
		return conflict(existing)
	}

	// As every provider call (R52): refused inside a database transaction, before anything is
	// stored, so a refused send leaves no payout behind.
	if err := driver.outside(ctx); err != nil {
		return nil, err
	}
	reference := "po_" + gateway.NewReference()[4:]
	destination, err := crypt.EncryptString(request.Destination)
	if err != nil {
		return nil, gateway.ErrConfig("cannot encrypt a payout destination: %v", err)
	}
	sctx := p.in(ctx, owner)
	now := store.Now(sctx)
	inserted, err := db.Table(store.Payouts).InsertOrIgnore(sctx, db.Values{
		"tenant_id":        owner.Key(),
		"provider":         provider,
		"reference":        reference,
		"idempotency_key":  request.IdempotencyKey,
		"amount_minor":     request.Amount.Minor,
		"currency":         string(request.Amount.Currency),
		"method":           request.Method,
		"destination":      destination,
		"destination_hint": destinationHint(request.Destination),
		"status":           string(PayoutPending),
		"created_at":       now,
		"updated_at":       now,
	})
	if err != nil {
		return nil, store.Wrap(err)
	}
	if inserted == 0 {
		// Lost a race on the idempotency key.
		existing, err := s.findBy(ctx, owner, "idempotency_key", request.IdempotencyKey)
		if err != nil {
			return nil, err
		}
		if existing == nil {
			return nil, gateway.ErrIdempotencyConflict(request.IdempotencyKey)
		}
		return conflict(existing)
	}

	result, sendErr := g.Send(ctx, config, reference, request)
	values := db.Values{}
	finished := false
	switch {
	case sendErr == nil:
		values["status"] = string(result.Status)
		values["provider_reference"] = nullable(result.ProviderReference)
		values["raw"] = store.JSONText(result.Raw)
		finished = result.Status != PayoutPending
	case isAmbiguous(sendErr):
		values["last_error"] = sendErr.Error()
	default:
		values["status"] = string(PayoutFailed)
		values["last_error"] = sendErr.Error()
	}
	if err := s.update(ctx, owner, reference, values, finished); err != nil {
		return nil, err
	}
	if sendErr != nil {
		return nil, sendErr
	}
	return s.findOrFail(ctx, reference)
}

func isAmbiguous(err error) bool {
	ge := gateway.AsError(err)
	return ge != nil && ge.IsAmbiguous()
}

// update changes a payout that is still pending (a finished payout never changes again).
func (s *Payouts) update(ctx context.Context, owner gateway.Owner, reference string, values db.Values, finished bool) error {
	sctx := s.payments.in(ctx, owner)
	now := store.Now(sctx)
	if finished {
		values["completed_at"] = now
	}
	values["updated_at"] = now
	_, err := db.Table(store.Payouts).WhereEq("tenant_id", owner.Key()).WhereEq("reference", reference).
		WhereEq("status", string(PayoutPending)).Update(sctx, values)
	return store.Wrap(err)
}

// Sync asks the provider for a pending payout's state and records it (a finished payout never
// changes again).
func (s *Payouts) Sync(ctx context.Context, reference string) (*Payout, error) {
	payout, err := s.findOrFail(ctx, reference)
	if err != nil {
		return nil, err
	}
	if payout.PayoutStatus() != PayoutPending {
		return payout, nil
	}
	p := s.payments
	owner := p.Owner(ctx)
	driver, err := p.DriverFor(ctx, owner, payout.Provider)
	if err != nil {
		return nil, err
	}
	g, err := p.e.PayoutGateway(driver.Config().Driver)
	if err != nil {
		return nil, err
	}
	if err := driver.outside(ctx); err != nil {
		return nil, err
	}
	result, err := g.Status(ctx, driver.Config(), payout.Reference, payout.ProviderReference)
	if err != nil {
		return nil, err
	}
	if err := s.update(ctx, owner, reference, db.Values{
		"status": string(result.Status),
		"raw":    store.JSONText(result.Raw),
	}, result.Status != PayoutPending); err != nil {
		return nil, err
	}
	return s.findOrFail(ctx, reference)
}
