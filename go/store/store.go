// Package store is egypay's persistence: the payment tables' rows and the operations the
// payment service runs on them.
//
// Every function runs its queries on the connection ctx carries (see db.From): bind a
// standalone *db.DB with conn.Context(ctx), or run inside an application. Inside [Transaction]
// the queries join the transaction. Every timestamp is taken from gateway.Now(ctx), so a test
// clock moves the whole store.
package store

import (
	"context"
	"encoding/json"
	"errors"
	"math/rand/v2"
	"strconv"
	"time"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// The payment tables.
const (
	Transactions = "payment_transactions"
	Events       = "payment_transaction_events"
	Refunds      = "payment_refunds"
	Receipts     = "payment_webhook_receipts"
	Outbox       = "payment_outbox"
	Intents      = "payment_intents"
	SavedCards   = "payment_saved_cards"
	Payouts      = "payment_payouts"
)

// Attempts is how many times a transaction runs when the database cancels it (deadlock,
// lock timeout, busy).
const Attempts = 8

// Now is the store's clock: gateway.Now(ctx) in UTC.
func Now(ctx context.Context) time.Time { return gateway.Now(ctx).UTC() }

// InTransaction reports whether ctx runs inside a database transaction (provider calls are
// refused there).
func InTransaction(ctx context.Context) bool { return db.InTransaction(ctx) }

// Transaction runs fn in a transaction on ctx's connection; queries made with fn's ctx join it.
// A transaction the database cancels (deadlock, lock timeout, busy) runs again from the start,
// up to [Attempts] times; nested, fn runs once as a savepoint and the outermost transaction
// retries.
func Transaction(ctx context.Context, fn func(ctx context.Context) error) error {
	attempts := Attempts
	if db.InTransaction(ctx) {
		attempts = 1
	}
	var err error
	for attempt := 1; ; attempt++ {
		err = db.Transaction(ctx, fn)
		if err == nil || attempt >= attempts || ctx.Err() != nil || !retryable(err) {
			break
		}
		time.Sleep(time.Duration(5*attempt+rand.IntN(7)) * time.Millisecond)
	}
	return Wrap(err)
}

func retryable(err error) bool {
	if ge := gateway.AsError(err); ge != nil {
		if ge.Code != gateway.CodeDatabase {
			return false
		}
		if ge.Retryable {
			return true
		}
	}
	switch db.FailureOf(err) {
	case db.Deadlock, db.LockTimeout:
		return true
	}
	return false
}

// Wrap turns a database error into a gateway `database` error (errors that already are
// gateway errors pass through).
func Wrap(err error) error {
	if err == nil {
		return nil
	}
	if gateway.AsError(err) != nil {
		return err
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return gateway.ErrDatabase(err, false)
	}
	switch db.FailureOf(err) {
	case db.Deadlock, db.LockTimeout, db.LostConnection:
		return gateway.ErrDatabase(err, true)
	}
	return gateway.ErrDatabase(err, false)
}

// JSONText is the JSON text of value (nil for a nil value).
func JSONText(value any) any {
	if value == nil {
		return nil
	}
	return string(gateway.MustJSON(value))
}

func decode(text *string) any {
	if text == nil || *text == "" {
		return nil
	}
	value, err := gateway.DecodeJSON([]byte(*text))
	if err != nil {
		return nil
	}
	return value
}

func optional[T any](value *T) any {
	if value == nil {
		return nil
	}
	return *value
}

// Source is where a status change came from.
type Source string

// The sources.
const (
	SourceCheckout Source = "checkout"
	SourceWebhook  Source = "webhook"
	SourceInquiry  Source = "inquiry"
	SourceRefund   Source = "refund"
	SourceVoid     Source = "void"
	SourceCapture  Source = "capture"
	SourceCancel   Source = "cancel"
	SourceManual   Source = "manual"
	SourceMirror   Source = "mirror"
)

// ParseSource parses a source name.
func ParseSource(value string) (Source, bool) {
	switch s := Source(value); s {
	case SourceCheckout, SourceWebhook, SourceInquiry, SourceRefund, SourceVoid, SourceCapture,
		SourceCancel, SourceManual, SourceMirror:
		return s, true
	}
	return "", false
}

// ---------------------------------------------------------------------------------------------
// Transactions

type transactionRow struct {
	ID                    int64      `db:"id"`
	TenantID              string     `db:"tenant_id"`
	Provider              string     `db:"provider"`
	Driver                string     `db:"driver"`
	Reference             string     `db:"reference"`
	ProviderReference     *string    `db:"provider_reference"`
	TransactionID         *string    `db:"transaction_id"`
	IdempotencyKey        *string    `db:"idempotency_key"`
	Fingerprint           *string    `db:"fingerprint"`
	AmountMinor           int64      `db:"amount_minor"`
	RefundedMinor         int64      `db:"refunded_minor"`
	Currency              string     `db:"currency"`
	Status                string     `db:"status"`
	RawStatus             *string    `db:"raw_status"`
	Method                *string    `db:"method"`
	Description           *string    `db:"description"`
	Action                *string    `db:"action"`
	Customer              *string    `db:"customer"`
	Metadata              *string    `db:"metadata"`
	RawRequest            *string    `db:"raw_request"`
	RawResponse           *string    `db:"raw_response"`
	LastError             *string    `db:"last_error"`
	AuthorizedAt          *time.Time `db:"authorized_at"`
	PaidAt                *time.Time `db:"paid_at"`
	FailedAt              *time.Time `db:"failed_at"`
	RefundedAt            *time.Time `db:"refunded_at"`
	VoidedAt              *time.Time `db:"voided_at"`
	ExpiredAt             *time.Time `db:"expired_at"`
	CancelledAt           *time.Time `db:"cancelled_at"`
	CreatedAt             *time.Time `db:"created_at"`
	UpdatedAt             *time.Time `db:"updated_at"`
	IntentID              *int64     `db:"intent_id"`
	Collector             string     `db:"collector"`
	BeneficiaryID         string     `db:"beneficiary_id"`
	MirrorOf              *string    `db:"mirror_of"`
	NeedsReview           bool       `db:"needs_review"`
	ReviewReason          *string    `db:"review_reason"`
	PaidMinor             *int64     `db:"paid_minor"`
	FxQuoteID             *int64     `db:"fx_quote_id"`
	BaseAmountMinor       *int64     `db:"base_amount_minor"`
	BaseCurrency          *string    `db:"base_currency"`
	RoutingRule           *string    `db:"routing_rule"`
	SettledMinor          *int64     `db:"settled_minor"`
	SettledCurrency       *string    `db:"settled_currency"`
	PayerCountry          *string    `db:"payer_country"`
	CustomerPaidMinor     *int64     `db:"customer_paid_minor"`
	CustomerPaidCurrency  *string    `db:"customer_paid_currency"`
	CompletionRequestedAt *time.Time `db:"completion_requested_at"`
}

// PaymentTransaction is a stored payment (a payment_transactions row).
type PaymentTransaction struct {
	ID                    int64
	TenantID              string
	Provider              string
	Driver                string
	Reference             string
	ProviderReference     *string
	TransactionID         *string
	IdempotencyKey        *string
	Amount                gateway.Money
	Refunded              gateway.Money
	Status                gateway.Status
	RawStatus             *string
	Method                *gateway.Method
	Description           *string
	Action                *gateway.Action
	Customer              any
	Metadata              map[string]any
	RawRequest            any
	RawResponse           any
	LastError             *string
	AuthorizedAt          *time.Time
	PaidAt                *time.Time
	FailedAt              *time.Time
	RefundedAt            *time.Time
	VoidedAt              *time.Time
	ExpiredAt             *time.Time
	CancelledAt           *time.Time
	CreatedAt             *time.Time
	UpdatedAt             *time.Time
	IntentID              *int64
	Collector             string
	BeneficiaryID         string
	MirrorOf              *string
	NeedsReview           bool
	ReviewReason          *string
	Paid                  *gateway.Money
	BaseAmount            *gateway.Money
	FxQuoteID             *int64
	RoutingRule           *string
	Settled               *gateway.Money
	PayerCountry          *string
	CustomerPaid          *gateway.Money
	CompletionRequestedAt *time.Time
	Fingerprint           *string
}

func moneyOf(minor *int64, currency *string) *gateway.Money {
	if minor == nil || currency == nil {
		return nil
	}
	c, err := gateway.ParseCurrency(*currency)
	if err != nil {
		return nil
	}
	m := gateway.NewMoney(*minor, c)
	return &m
}

func (row *transactionRow) payment() (*PaymentTransaction, error) {
	currency, err := gateway.ParseCurrency(row.Currency)
	if err != nil {
		return nil, err
	}
	status, err := gateway.ParseStatus(row.Status)
	if err != nil {
		return nil, gateway.ErrFramework("unknown stored payment status `%s`", row.Status)
	}
	p := &PaymentTransaction{
		ID: row.ID, TenantID: row.TenantID, Provider: row.Provider, Driver: row.Driver,
		Reference: row.Reference, ProviderReference: row.ProviderReference,
		TransactionID: row.TransactionID, IdempotencyKey: row.IdempotencyKey,
		Amount:   gateway.NewMoney(row.AmountMinor, currency),
		Refunded: gateway.NewMoney(row.RefundedMinor, currency),
		Status:   status, RawStatus: row.RawStatus, Description: row.Description,
		Customer: decode(row.Customer), RawRequest: decode(row.RawRequest),
		RawResponse: decode(row.RawResponse), LastError: row.LastError,
		AuthorizedAt: row.AuthorizedAt, PaidAt: row.PaidAt, FailedAt: row.FailedAt,
		RefundedAt: row.RefundedAt, VoidedAt: row.VoidedAt, ExpiredAt: row.ExpiredAt,
		CancelledAt: row.CancelledAt, CreatedAt: row.CreatedAt, UpdatedAt: row.UpdatedAt,
		IntentID: row.IntentID, Collector: row.Collector, BeneficiaryID: row.BeneficiaryID,
		MirrorOf: row.MirrorOf, NeedsReview: row.NeedsReview, ReviewReason: row.ReviewReason,
		BaseAmount: moneyOf(row.BaseAmountMinor, row.BaseCurrency), FxQuoteID: row.FxQuoteID,
		RoutingRule: row.RoutingRule, Settled: moneyOf(row.SettledMinor, row.SettledCurrency),
		PayerCountry:          row.PayerCountry,
		CustomerPaid:          moneyOf(row.CustomerPaidMinor, row.CustomerPaidCurrency),
		CompletionRequestedAt: row.CompletionRequestedAt, Fingerprint: row.Fingerprint,
	}
	if row.PaidMinor != nil {
		m := gateway.NewMoney(*row.PaidMinor, currency)
		p.Paid = &m
	}
	if row.Method != nil && *row.Method != "" {
		var m gateway.Method
		if json.Unmarshal([]byte(*row.Method), &m) == nil {
			p.Method = &m
		}
	}
	if row.Action != nil && *row.Action != "" {
		var a gateway.Action
		if json.Unmarshal([]byte(*row.Action), &a) == nil {
			p.Action = &a
		}
	}
	if meta, ok := decode(row.Metadata).(map[string]any); ok {
		p.Metadata = meta
	} else {
		p.Metadata = map[string]any{}
	}
	return p, nil
}

// IsMirror reports whether the row mirrors a payment the central application collected.
func (p *PaymentTransaction) IsMirror() bool { return p.Collector != "" }

// Owner is the row's owner ("" for central).
func (p *PaymentTransaction) Owner() gateway.Owner { return gateway.Owner(p.TenantID) }

// Refundable is what can still be refunded (amount minus refunded, never negative).
func (p *PaymentTransaction) Refundable() gateway.Money {
	return gateway.NewMoney(max(p.Amount.Minor-p.Refunded.Minor, 0), p.Amount.Currency)
}

// PaymentRef is what a driver needs to act on the payment.
func (p *PaymentTransaction) PaymentRef() *gateway.PaymentRef {
	ref := &gateway.PaymentRef{Reference: p.Reference, ProviderReference: p.ProviderReference,
		TransactionID: p.TransactionID, Amount: p.Amount}
	if asked, _ := p.Metadata["egypay_save_card"].(bool); asked {
		if customer, ok := p.Customer.(map[string]any); ok {
			if id, ok := customer["id"].(string); ok && id != "" {
				ref.SaveCardFor = &id
			}
		}
	}
	return ref
}

// Frontend is the payment as a frontend may see it.
func (p *PaymentTransaction) Frontend() map[string]any {
	var link any
	var action any
	if p.Action != nil {
		if l, ok := p.Action.Link(); ok {
			link = l
		}
		action = gateway.ToValue(p.Action)
	}
	var paidAt any
	if p.PaidAt != nil {
		paidAt = p.PaidAt.UTC().Format(time.RFC3339Nano)
	}
	return map[string]any{
		"reference":      p.Reference,
		"provider":       p.Provider,
		"status":         string(p.Status),
		"amount":         p.Amount.Decimal(),
		"amount_minor":   p.Amount.Minor,
		"refunded_minor": p.Refunded.Minor,
		"currency":       string(p.Amount.Currency),
		"link":           link,
		"action":         action,
		"paid_at":        paidAt,
		"needs_review":   p.NeedsReview,
	}
}

// NewTransaction is a payment row to reserve.
type NewTransaction struct {
	TenantID       string
	Provider       string
	Driver         string
	Reference      string
	IdempotencyKey *string
	Fingerprint    string
	Amount         gateway.Money
	Method         *gateway.Method
	Description    *string
	Customer       any
	Metadata       map[string]any
	IntentID       *int64
	BeneficiaryID  string
	BaseAmount     *gateway.Money
	FxQuoteID      *int64
	RoutingRule    *string
}

// InsertTransaction reserves a pending row; false when the reference or idempotency key is
// already taken.
func InsertTransaction(ctx context.Context, n NewTransaction) (int64, bool, error) {
	now := Now(ctx)
	metadata := n.Metadata
	if metadata == nil {
		metadata = map[string]any{}
	}
	values := db.Values{
		"tenant_id":       n.TenantID,
		"provider":        n.Provider,
		"driver":          n.Driver,
		"reference":       n.Reference,
		"idempotency_key": optional(n.IdempotencyKey),
		"fingerprint":     n.Fingerprint,
		"amount_minor":    n.Amount.Minor,
		"refunded_minor":  int64(0),
		"currency":        string(n.Amount.Currency),
		"status":          string(gateway.StatusPending),
		"method":          nil,
		"description":     optional(n.Description),
		"customer":        JSONText(n.Customer),
		"metadata":        JSONText(metadata),
		"intent_id":       optional(n.IntentID),
		"collector":       "",
		"beneficiary_id":  n.BeneficiaryID,
		"needs_review":    false,
		"created_at":      now,
		"updated_at":      now,
	}
	if n.Method != nil {
		values["method"] = JSONText(n.Method)
	}
	if n.BaseAmount != nil {
		values["base_amount_minor"] = n.BaseAmount.Minor
		values["base_currency"] = string(n.BaseAmount.Currency)
	}
	if n.FxQuoteID != nil {
		values["fx_quote_id"] = *n.FxQuoteID
	}
	if n.RoutingRule != nil {
		values["routing_rule"] = *n.RoutingRule
	}
	inserted, err := db.Table(Transactions).InsertOrIgnore(ctx, values)
	if err != nil {
		return 0, false, Wrap(err)
	}
	if inserted == 0 {
		return 0, false, nil
	}
	id, err := db.Table(Transactions).WhereEq("tenant_id", n.TenantID).WhereEq("reference", n.Reference).Value[int64](ctx, "id")
	if err != nil {
		return 0, false, Wrap(err)
	}
	return id, true, nil
}

func first(ctx context.Context, q *db.Query) (*PaymentTransaction, error) {
	row, err := q.First[transactionRow](ctx)
	if err != nil {
		if db.IsNotFound(err) {
			return nil, nil
		}
		return nil, Wrap(err)
	}
	return row.payment()
}

// Find is the payment of owner tenantID with reference (nil when there is none).
func Find(ctx context.Context, tenantID, reference string) (*PaymentTransaction, error) {
	return first(ctx, db.Table(Transactions).WhereEq("tenant_id", tenantID).WhereEq("reference", reference))
}

// FindID is the payment with id (nil when there is none).
func FindID(ctx context.Context, id int64) (*PaymentTransaction, error) {
	return first(ctx, db.Table(Transactions).WhereEq("id", id))
}

// Lock reads the payment with id under a row lock (call it inside [Transaction]).
func Lock(ctx context.Context, id int64) (*PaymentTransaction, error) {
	p, err := first(ctx, db.Table(Transactions).WhereEq("id", id).LockForUpdate())
	if err != nil {
		return nil, err
	}
	if p == nil {
		return nil, gateway.ErrNotFound("payment transaction #" + strconv.FormatInt(id, 10))
	}
	return p, nil
}

// FindByIdempotencyKey is the payment of owner tenantID with an idempotency key.
func FindByIdempotencyKey(ctx context.Context, tenantID, key string) (*PaymentTransaction, error) {
	return first(ctx, db.Table(Transactions).WhereEq("tenant_id", tenantID).WhereEq("idempotency_key", key))
}

// FindForProvider locates the payment a provider names: by reference, then the provider's
// payment id, then its transaction id, among owner tenantID's own payments on provider.
func FindForProvider(ctx context.Context, tenantID, provider string, reference, providerReference, transactionID *string) (*PaymentTransaction, error) {
	scope := func() *db.Query {
		return db.Table(Transactions).WhereEq("tenant_id", tenantID).WhereEq("provider", provider).WhereEq("collector", "")
	}
	for _, try := range []struct {
		column string
		value  *string
	}{{"reference", reference}, {"provider_reference", providerReference}, {"transaction_id", transactionID}} {
		if try.value == nil || *try.value == "" {
			continue
		}
		found, err := first(ctx, scope().WhereEq(try.column, *try.value))
		if err != nil || found != nil {
			return found, err
		}
	}
	return nil, nil
}

// UpdateIfStatus updates the payment only while its status is still from; false when another
// writer moved it first.
func UpdateIfStatus(ctx context.Context, id int64, from gateway.Status, values db.Values) (bool, error) {
	values["updated_at"] = Now(ctx)
	n, err := db.Table(Transactions).WhereEq("id", id).WhereEq("status", string(from)).Update(ctx, values)
	if err != nil {
		return false, Wrap(err)
	}
	return n == 1, nil
}

// ClaimCompletion claims the right to ask the provider to complete an open payment (once per
// staleSeconds).
func ClaimCompletion(ctx context.Context, id int64, staleSeconds int64) (bool, error) {
	now := Now(ctx)
	stale := now.Add(-time.Duration(staleSeconds) * time.Second)
	n, err := db.Table(Transactions).WhereEq("id", id).
		WhereIn("status", []string{string(gateway.StatusPending), string(gateway.StatusRequiresAction)}).
		WhereGroup(func(q *db.Query) *db.Query {
			return q.WhereNull("completion_requested_at").OrWhereLt("completion_requested_at", stale)
		}).
		Update(ctx, db.Values{"completion_requested_at": now, "updated_at": now})
	if err != nil {
		return false, Wrap(err)
	}
	return n == 1, nil
}

// Update updates the payment (and its updated_at).
func Update(ctx context.Context, id int64, values db.Values) error {
	if values == nil {
		values = db.Values{}
	}
	values["updated_at"] = Now(ctx)
	_, err := db.Table(Transactions).WhereEq("id", id).Update(ctx, values)
	return Wrap(err)
}

// Delete removes the payment and its history.
func Delete(ctx context.Context, id int64) error {
	if _, err := db.Table(Events).WhereEq("payment_transaction_id", id).Delete(ctx); err != nil {
		return Wrap(err)
	}
	_, err := db.Table(Transactions).WhereEq("id", id).Delete(ctx)
	return Wrap(err)
}

// DeleteByIdempotencyKey removes the payment that holds an idempotency key.
func DeleteByIdempotencyKey(ctx context.Context, tenantID, key string) error {
	p, err := FindByIdempotencyKey(ctx, tenantID, key)
	if err != nil || p == nil {
		return err
	}
	return Delete(ctx, p.ID)
}

// Touch moves the payment's updated_at to now.
func Touch(ctx context.Context, id int64) error { return Update(ctx, id, nil) }

// FlagReview marks the payment for a person to look at.
func FlagReview(ctx context.Context, id int64, reason string) error {
	return Update(ctx, id, db.Values{"needs_review": true, "review_reason": reason})
}

// StaleOpen lists open payments last touched before before and created after notBefore
// (oldest first).
func StaleOpen(ctx context.Context, before, notBefore time.Time, limit int, tenantID *string) ([]*PaymentTransaction, error) {
	q := db.Table(Transactions).
		WhereIn("status", []string{string(gateway.StatusPending), string(gateway.StatusRequiresAction)}).
		WhereLt("updated_at", before.UTC()).
		WhereGt("created_at", notBefore.UTC()).
		WhereEq("collector", "")
	if tenantID != nil {
		q = q.WhereEq("tenant_id", *tenantID)
	}
	rows, err := q.OrderBy("updated_at").OrderBy("id").Limit(limit).Get[transactionRow](ctx)
	if err != nil {
		return nil, Wrap(err)
	}
	out := make([]*PaymentTransaction, 0, len(rows))
	for i := range rows {
		p, err := rows[i].payment()
		if err != nil {
			return nil, err
		}
		out = append(out, p)
	}
	return out, nil
}

// ---------------------------------------------------------------------------------------------
// History

// TransactionEvent is one row of a payment's history.
type TransactionEvent struct {
	ID                   int64      `db:"id"`
	TenantID             string     `db:"tenant_id"`
	PaymentTransactionID int64      `db:"payment_transaction_id"`
	FromStatus           *string    `db:"from_status"`
	ToStatus             string     `db:"to_status"`
	Source               string     `db:"source"`
	RawStatus            *string    `db:"raw_status"`
	Note                 *string    `db:"note"`
	Payload              *string    `db:"payload"`
	CreatedAt            *time.Time `db:"created_at"`
}

// RecordEvent appends a history row and returns its id.
func RecordEvent(ctx context.Context, id int64, from *gateway.Status, to gateway.Status, source Source, rawStatus, note *string, payload any) (int64, error) {
	tenantID, err := db.Table(Transactions).WhereEq("id", id).Value[string](ctx, "tenant_id")
	if err != nil && !db.IsNotFound(err) {
		return 0, Wrap(err)
	}
	var fromValue any
	if from != nil {
		fromValue = string(*from)
	}
	var payloadValue any
	if payload != nil {
		payloadValue = JSONText(payload)
	}
	if err := db.Table(Events).Insert(ctx, db.Values{
		"tenant_id":              tenantID,
		"payment_transaction_id": id,
		"from_status":            fromValue,
		"to_status":              string(to),
		"source":                 string(source),
		"raw_status":             optional(rawStatus),
		"note":                   optional(note),
		"payload":                payloadValue,
		"created_at":             Now(ctx),
	}); err != nil {
		return 0, Wrap(err)
	}
	last, err := db.Table(Events).WhereEq("payment_transaction_id", id).OrderByDesc("id").Value[int64](ctx, "id")
	if err != nil {
		return 0, Wrap(err)
	}
	return last, nil
}

// History is a payment's history, oldest first.
func History(ctx context.Context, id int64) ([]TransactionEvent, error) {
	rows, err := db.Table(Events).WhereEq("payment_transaction_id", id).OrderBy("id").Get[TransactionEvent](ctx)
	return rows, Wrap(err)
}

// ---------------------------------------------------------------------------------------------
// Refunds

// PaymentRefund is a refund of a payment (a payment_refunds row).
type PaymentRefund struct {
	ID                   int64      `db:"id"`
	PaymentTransactionID int64      `db:"payment_transaction_id"`
	TenantID             string     `db:"tenant_id"`
	RefundReference      string     `db:"refund_reference"`
	IdempotencyKey       *string    `db:"idempotency_key"`
	AmountMinor          int64      `db:"amount_minor"`
	Currency             string     `db:"currency"`
	Status               string     `db:"status"`
	Reason               *string    `db:"reason"`
	ProviderID           *string    `db:"provider_id"`
	Raw                  *string    `db:"raw"`
	LastError            *string    `db:"last_error"`
	CreatedAt            *time.Time `db:"created_at"`
	UpdatedAt            *time.Time `db:"updated_at"`
	BaseAmountMinor      *int64     `db:"base_amount_minor"`
}

// Amount is the refund's amount.
func (r *PaymentRefund) Amount() (gateway.Money, error) {
	c, err := gateway.ParseCurrency(r.Currency)
	if err != nil {
		return gateway.Money{}, err
	}
	return gateway.NewMoney(r.AmountMinor, c), nil
}

// InsertRefund reserves a pending refund; nil when the refund reference is already taken.
func InsertRefund(ctx context.Context, p *PaymentTransaction, refundReference string, idempotencyKey *string, amount gateway.Money, reason *string) (*PaymentRefund, error) {
	now := Now(ctx)
	inserted, err := db.Table(Refunds).InsertOrIgnore(ctx, db.Values{
		"payment_transaction_id": p.ID,
		"tenant_id":              p.TenantID,
		"refund_reference":       refundReference,
		"idempotency_key":        optional(idempotencyKey),
		"amount_minor":           amount.Minor,
		"currency":               string(amount.Currency),
		"status":                 "pending",
		"reason":                 optional(reason),
		"created_at":             now,
		"updated_at":             now,
	})
	if err != nil {
		return nil, Wrap(err)
	}
	if inserted == 0 {
		return nil, nil
	}
	return FindRefund(ctx, p.TenantID, refundReference)
}

// FindRefund is owner tenantID's refund with a refund reference (nil when there is none).
func FindRefund(ctx context.Context, tenantID, refundReference string) (*PaymentRefund, error) {
	row, err := db.Table(Refunds).WhereEq("tenant_id", tenantID).WhereEq("refund_reference", refundReference).First[PaymentRefund](ctx)
	if err != nil {
		if db.IsNotFound(err) {
			return nil, nil
		}
		return nil, Wrap(err)
	}
	return &row, nil
}

// RefundsOf lists a payment's refunds, oldest first.
func RefundsOf(ctx context.Context, paymentID int64) ([]PaymentRefund, error) {
	rows, err := db.Table(Refunds).WhereEq("payment_transaction_id", paymentID).OrderBy("id").Get[PaymentRefund](ctx)
	return rows, Wrap(err)
}

// UpdateRefund updates a refund (and its updated_at).
func UpdateRefund(ctx context.Context, id int64, values db.Values) error {
	values["updated_at"] = Now(ctx)
	_, err := db.Table(Refunds).WhereEq("id", id).Update(ctx, values)
	return Wrap(err)
}

// ---------------------------------------------------------------------------------------------
// Webhook receipts

// WebhookReceipt is a verified webhook egypay received (a payment_webhook_receipts row).
type WebhookReceipt struct {
	ID          int64      `db:"id"`
	TenantID    string     `db:"tenant_id"`
	Provider    string     `db:"provider"`
	EventKey    string     `db:"event_key"`
	Status      string     `db:"status"`
	Reference   *string    `db:"reference"`
	Attempts    int64      `db:"attempts"`
	Event       string     `db:"event"`
	LastError   *string    `db:"last_error"`
	ProcessedAt *time.Time `db:"processed_at"`
	CreatedAt   *time.Time `db:"created_at"`
	UpdatedAt   *time.Time `db:"updated_at"`
	ClaimedAt   *time.Time `db:"claimed_at"`
	Format      *string    `db:"format"`
}

// WebhookEvent decodes the stored event.
func (r *WebhookReceipt) WebhookEvent() (*gateway.WebhookEvent, error) {
	var event gateway.WebhookEvent
	if err := json.Unmarshal([]byte(r.Event), &event); err != nil {
		return nil, gateway.ErrFramework("stored webhook event: %v", err)
	}
	return &event, nil
}

func eventKey(key string) string {
	runes := []rune(key)
	if len(runes) > 191 {
		return string(runes[:191])
	}
	return key
}

// InsertReceipt stores a verified event; false when its event key was received before.
func InsertReceipt(ctx context.Context, tenantID, provider string, event *gateway.WebhookEvent, format string) (bool, error) {
	now := Now(ctx)
	inserted, err := db.Table(Receipts).InsertOrIgnore(ctx, db.Values{
		"tenant_id":  tenantID,
		"provider":   provider,
		"event_key":  eventKey(event.EventKey),
		"status":     "received",
		"reference":  optional(event.Reference),
		"attempts":   int64(0),
		"event":      string(gateway.MustJSON(event)),
		"format":     format,
		"created_at": now,
		"updated_at": now,
	})
	if err != nil {
		return false, Wrap(err)
	}
	return inserted > 0, nil
}

func firstReceipt(ctx context.Context, q *db.Query) (*WebhookReceipt, error) {
	row, err := q.First[WebhookReceipt](ctx)
	if err != nil {
		if db.IsNotFound(err) {
			return nil, nil
		}
		return nil, Wrap(err)
	}
	return &row, nil
}

// FindReceipt is the receipt of an event key.
func FindReceipt(ctx context.Context, tenantID, provider, key string) (*WebhookReceipt, error) {
	return firstReceipt(ctx, db.Table(Receipts).WhereEq("tenant_id", tenantID).WhereEq("provider", provider).WhereEq("event_key", eventKey(key)))
}

// FindReceiptID is the receipt with id.
func FindReceiptID(ctx context.Context, id int64) (*WebhookReceipt, error) {
	return firstReceipt(ctx, db.Table(Receipts).WhereEq("id", id))
}

// RetryableReceipts lists receipts to process again: failed or never processed, or stuck in
// processing, last touched before before, with fewer than maxAttempts attempts.
func RetryableReceipts(ctx context.Context, tenantID string, before time.Time, limit int, maxAttempts int64) ([]WebhookReceipt, error) {
	rows, err := db.Table(Receipts).WhereEq("tenant_id", tenantID).
		WhereGroup(func(q *db.Query) *db.Query {
			return q.WhereIn("status", []string{"failed", "received"}).
				OrWhereGroup(func(q *db.Query) *db.Query {
					return q.WhereEq("status", "processing").WhereLt("claimed_at", before.UTC())
				})
		}).
		WhereLt("updated_at", before.UTC()).
		WhereLt("attempts", maxAttempts).
		OrderBy("id").Limit(limit).Get[WebhookReceipt](ctx)
	return rows, Wrap(err)
}

// ClaimReceipt claims a receipt for processing; false when another worker holds it.
func ClaimReceipt(ctx context.Context, id int64, staleSeconds int64) (bool, error) {
	now := Now(ctx)
	stale := now.Add(-time.Duration(staleSeconds) * time.Second)
	n, err := db.Table(Receipts).WhereEq("id", id).
		WhereGroup(func(q *db.Query) *db.Query {
			return q.WhereIn("status", []string{"received", "failed"}).
				OrWhereGroup(func(q *db.Query) *db.Query {
					return q.WhereEq("status", "processing").WhereLt("claimed_at", stale)
				})
		}).
		Update(ctx, db.Values{"status": "processing", "claimed_at": now, "updated_at": now})
	if err != nil {
		return false, Wrap(err)
	}
	return n == 1, nil
}

// MarkReceipt records how processing a receipt ended, and counts the attempt.
func MarkReceipt(ctx context.Context, id int64, status string, reference, lastError *string) error {
	now := Now(ctx)
	values := db.Values{"status": status, "last_error": optional(lastError), "updated_at": now}
	if reference != nil {
		values["reference"] = *reference
	}
	if status == "processed" || status == "ignored" {
		values["processed_at"] = now
	}
	if _, err := db.Table(Receipts).WhereEq("id", id).Update(ctx, values); err != nil {
		return Wrap(err)
	}
	_, err := db.Table(Receipts).WhereEq("id", id).Increment(ctx, "attempts", int64(1))
	return Wrap(err)
}

// ---------------------------------------------------------------------------------------------
// Outbox

// OutboxEntry is an event waiting to be delivered after its transaction committed (a
// payment_outbox row).
type OutboxEntry struct {
	ID                   int64      `db:"id"`
	TenantID             string     `db:"tenant_id"`
	PaymentTransactionID int64      `db:"payment_transaction_id"`
	Kind                 string     `db:"kind"`
	DedupeKey            string     `db:"dedupe_key"`
	Payload              string     `db:"payload"`
	Status               string     `db:"status"`
	Attempts             int64      `db:"attempts"`
	LastError            *string    `db:"last_error"`
	ClaimedAt            *time.Time `db:"claimed_at"`
	DeliveredAt          *time.Time `db:"delivered_at"`
	CreatedAt            *time.Time `db:"created_at"`
	UpdatedAt            *time.Time `db:"updated_at"`
}

// PayloadValue decodes the entry's payload.
func (e *OutboxEntry) PayloadValue() map[string]any {
	value, _ := decode(&e.Payload).(map[string]any)
	if value == nil {
		value = map[string]any{}
	}
	return value
}

// InsertOutbox queues an event; false when the dedupe key was queued before.
func InsertOutbox(ctx context.Context, tenantID string, paymentID int64, kind, dedupeKey string, payload any) (int64, bool, error) {
	now := Now(ctx)
	inserted, err := db.Table(Outbox).InsertOrIgnore(ctx, db.Values{
		"tenant_id":              tenantID,
		"payment_transaction_id": paymentID,
		"kind":                   kind,
		"dedupe_key":             dedupeKey,
		"payload":                string(gateway.MustJSON(payload)),
		"status":                 "pending",
		"attempts":               int64(0),
		"created_at":             now,
		"updated_at":             now,
	})
	if err != nil {
		return 0, false, Wrap(err)
	}
	if inserted == 0 {
		return 0, false, nil
	}
	id, err := db.Table(Outbox).WhereEq("tenant_id", tenantID).WhereEq("dedupe_key", dedupeKey).Value[int64](ctx, "id")
	if err != nil {
		return 0, false, Wrap(err)
	}
	return id, true, nil
}

func firstOutbox(ctx context.Context, id int64) (*OutboxEntry, error) {
	row, err := db.Table(Outbox).WhereEq("id", id).First[OutboxEntry](ctx)
	if err != nil {
		if db.IsNotFound(err) {
			return nil, nil
		}
		return nil, Wrap(err)
	}
	return &row, nil
}

// ClaimOutbox claims an entry for delivery; nil when another worker holds it or it is done.
func ClaimOutbox(ctx context.Context, id int64, staleSeconds int64) (*OutboxEntry, error) {
	now := Now(ctx)
	stale := now.Add(-time.Duration(staleSeconds) * time.Second)
	n, err := db.Table(Outbox).WhereEq("id", id).
		WhereGroup(func(q *db.Query) *db.Query {
			return q.WhereEq("status", "pending").OrWhereGroup(func(q *db.Query) *db.Query {
				return q.WhereEq("status", "delivering").WhereLt("claimed_at", stale)
			})
		}).
		Update(ctx, db.Values{"status": "delivering", "claimed_at": now, "updated_at": now})
	if err != nil {
		return nil, Wrap(err)
	}
	if n != 1 {
		return nil, nil
	}
	return firstOutbox(ctx, id)
}

// FinishOutbox records a delivery: delivered, or back to pending with the error (failed after
// maxAttempts).
func FinishOutbox(ctx context.Context, id int64, deliveryError *string, maxAttempts int64) error {
	now := Now(ctx)
	row, err := firstOutbox(ctx, id)
	if err != nil {
		return err
	}
	attempts := int64(1)
	if row != nil {
		attempts = row.Attempts + 1
	}
	var values db.Values
	if deliveryError == nil {
		values = db.Values{"status": "delivered", "delivered_at": now, "last_error": nil}
	} else {
		status := "pending"
		if attempts >= maxAttempts {
			status = "failed"
		}
		values = db.Values{"status": status, "last_error": *deliveryError}
	}
	values["attempts"] = attempts
	values["updated_at"] = now
	_, err = db.Table(Outbox).WhereEq("id", id).Update(ctx, values)
	return Wrap(err)
}

// PendingOutbox lists undelivered entries last touched before before, oldest first.
func PendingOutbox(ctx context.Context, tenantID *string, before time.Time, limit int) ([]OutboxEntry, error) {
	q := db.Table(Outbox).WhereIn("status", []string{"pending", "delivering"}).WhereLt("updated_at", before.UTC())
	if tenantID != nil {
		q = q.WhereEq("tenant_id", *tenantID)
	}
	rows, err := q.OrderBy("id").Limit(limit).Get[OutboxEntry](ctx)
	return rows, Wrap(err)
}

// OutboxFor lists a payment's outbox entries, oldest first.
func OutboxFor(ctx context.Context, paymentID int64) ([]OutboxEntry, error) {
	rows, err := db.Table(Outbox).WhereEq("payment_transaction_id", paymentID).OrderBy("id").Get[OutboxEntry](ctx)
	return rows, Wrap(err)
}

// ---------------------------------------------------------------------------------------------
// Mirrors

// FindMirror is owner tenantID's mirror of a centrally collected payment.
func FindMirror(ctx context.Context, tenantID, reference string) (*PaymentTransaction, error) {
	return first(ctx, db.Table(Transactions).WhereEq("tenant_id", tenantID).WhereEq("reference", reference).WhereEq("collector", "central"))
}

// InsertMirror stores owner tenantID's mirror of a central payment (once).
func InsertMirror(ctx context.Context, tenantID string, central *PaymentTransaction) error {
	now := Now(ctx)
	values := db.Values{
		"tenant_id":          tenantID,
		"provider":           central.Provider,
		"driver":             central.Driver,
		"reference":          central.Reference,
		"provider_reference": optional(central.ProviderReference),
		"transaction_id":     optional(central.TransactionID),
		"amount_minor":       central.Amount.Minor,
		"refunded_minor":     int64(0),
		"currency":           string(central.Amount.Currency),
		"status":             string(gateway.StatusPending),
		"method":             nil,
		"description":        optional(central.Description),
		"action":             nil,
		"customer":           JSONText(central.Customer),
		"metadata":           JSONText(central.Metadata),
		"collector":          "central",
		"beneficiary_id":     "",
		"mirror_of":          central.Reference,
		"needs_review":       false,
		"created_at":         now,
		"updated_at":         now,
	}
	if central.Method != nil {
		values["method"] = JSONText(central.Method)
	}
	if central.Action != nil {
		values["action"] = JSONText(central.Action)
	}
	_, err := db.Table(Transactions).InsertOrIgnore(ctx, values)
	return Wrap(err)
}
