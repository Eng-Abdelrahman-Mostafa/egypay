package store

import (
	"context"
	"strconv"
	"time"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// Quotes is the table of exchange rates locked for intents.
const Quotes = "payment_fx_quotes"

// RoutingRules is the table of routing rules, one row per rule.
const RoutingRules = "payment_routing_rules"

type intentRow struct {
	ID                int64      `db:"id"`
	TenantID          string     `db:"tenant_id"`
	Reference         string     `db:"reference"`
	IdempotencyKey    *string    `db:"idempotency_key"`
	Fingerprint       *string    `db:"fingerprint"`
	AmountMinor       int64      `db:"amount_minor"`
	Currency          string     `db:"currency"`
	Status            string     `db:"status"`
	Description       *string    `db:"description"`
	Customer          *string    `db:"customer"`
	Items             *string    `db:"items"`
	Metadata          *string    `db:"metadata"`
	Options           *string    `db:"options"`
	BeneficiaryID     string     `db:"beneficiary_id"`
	PaidTransactionID *int64     `db:"paid_transaction_id"`
	PaidAt            *time.Time `db:"paid_at"`
	CreatedAt         *time.Time `db:"created_at"`
	UpdatedAt         *time.Time `db:"updated_at"`
	RoutingDecision   *string    `db:"routing_decision"`
	RulesHash         *string    `db:"rules_hash"`
	Country           *string    `db:"country"`
	Context           *string    `db:"context"`
}

// PaymentIntent is what is to be paid, before a gateway is chosen (a payment_intents row). Every
// gateway attempt is a PaymentTransaction with this intent's id.
type PaymentIntent struct {
	ID       int64
	TenantID string
	// Reference is the intent's reference (pi_…, unguessable).
	Reference      string
	IdempotencyKey *string
	Amount         gateway.Money
	// Status is open, paid or cancelled.
	Status      string
	Description *string
	Customer    any
	Items       any
	Metadata    map[string]any
	// BeneficiaryID is the tenant a central intent collects for ("" otherwise).
	BeneficiaryID     string
	PaidTransactionID *int64
	PaidAt            *time.Time
	CreatedAt         *time.Time
	UpdatedAt         *time.Time
	// RulesHash is the hash of the routing rules its decision was taken with (nil: no rules).
	RulesHash *string
	// Country is the resolved customer country.
	Country *string
	// Template is the checkout request every attempt starts from (JSON).
	Template string
	// RoutingDecision is the stored routing plan (JSON), nil until rules decided it.
	RoutingDecision *string
	// Context is the redacted routing context (JSON).
	Context     *string
	Fingerprint *string
}

// IsOpen reports whether more attempts may start (not paid, not cancelled).
func (i *PaymentIntent) IsOpen() bool { return i.Status == "open" }

// Frontend is the JSON a frontend reads.
func (i *PaymentIntent) Frontend() map[string]any {
	return map[string]any{
		"reference":    i.Reference,
		"status":       i.Status,
		"amount":       i.Amount.Decimal(),
		"amount_minor": i.Amount.Minor,
		"currency":     string(i.Amount.Currency),
	}
}

func (row *intentRow) intent() (*PaymentIntent, error) {
	currency, err := gateway.ParseCurrency(row.Currency)
	if err != nil {
		return nil, err
	}
	metadata, _ := decode(row.Metadata).(map[string]any)
	if metadata == nil {
		metadata = map[string]any{}
	}
	template := ""
	if row.Options != nil {
		template = *row.Options
	}
	return &PaymentIntent{
		ID: row.ID, TenantID: row.TenantID, Reference: row.Reference, IdempotencyKey: row.IdempotencyKey,
		Amount: gateway.NewMoney(row.AmountMinor, currency), Status: row.Status, Description: row.Description,
		Customer: decode(row.Customer), Items: decode(row.Items), Metadata: metadata,
		BeneficiaryID: row.BeneficiaryID, PaidTransactionID: row.PaidTransactionID, PaidAt: row.PaidAt,
		CreatedAt: row.CreatedAt, UpdatedAt: row.UpdatedAt, RulesHash: row.RulesHash, Country: row.Country,
		Template: template, RoutingDecision: row.RoutingDecision, Context: row.Context, Fingerprint: row.Fingerprint,
	}, nil
}

// NewIntent is a new intent row.
type NewIntent struct {
	TenantID       string
	Reference      string
	IdempotencyKey *string
	Fingerprint    string
	Amount         gateway.Money
	Description    *string
	Customer       any
	Items          any
	Metadata       map[string]any
	Template       any
	BeneficiaryID  string
}

// InsertIntent inserts an open intent; nil when the reference or idempotency key is taken.
func InsertIntent(ctx context.Context, n NewIntent) (*PaymentIntent, error) {
	now := Now(ctx)
	metadata := n.Metadata
	if metadata == nil {
		metadata = map[string]any{}
	}
	inserted, err := db.Table(Intents).InsertOrIgnore(ctx, db.Values{
		"tenant_id":       n.TenantID,
		"reference":       n.Reference,
		"idempotency_key": optional(n.IdempotencyKey),
		"fingerprint":     n.Fingerprint,
		"amount_minor":    n.Amount.Minor,
		"currency":        string(n.Amount.Currency),
		"status":          "open",
		"description":     optional(n.Description),
		"customer":        JSONText(n.Customer),
		"items":           JSONText(n.Items),
		"metadata":        JSONText(metadata),
		"options":         JSONText(n.Template),
		"beneficiary_id":  n.BeneficiaryID,
		"created_at":      now,
		"updated_at":      now,
	})
	if err != nil {
		return nil, Wrap(err)
	}
	if inserted == 0 {
		return nil, nil
	}
	return FindIntent(ctx, n.TenantID, n.Reference)
}

func firstIntent(ctx context.Context, q *db.Query) (*PaymentIntent, error) {
	row, err := q.First[intentRow](ctx)
	if err != nil {
		if db.IsNotFound(err) {
			return nil, nil
		}
		return nil, Wrap(err)
	}
	return row.intent()
}

// FindIntent is the intent of owner tenantID with reference (nil when there is none).
func FindIntent(ctx context.Context, tenantID, reference string) (*PaymentIntent, error) {
	return firstIntent(ctx, db.Table(Intents).WhereEq("tenant_id", tenantID).WhereEq("reference", reference))
}

// FindIntentID is the intent with id (nil when there is none).
func FindIntentID(ctx context.Context, id int64) (*PaymentIntent, error) {
	return firstIntent(ctx, db.Table(Intents).WhereEq("id", id))
}

// FindIntentByKey is the intent of owner tenantID with an idempotency key.
func FindIntentByKey(ctx context.Context, tenantID, key string) (*PaymentIntent, error) {
	return firstIntent(ctx, db.Table(Intents).WhereEq("tenant_id", tenantID).WhereEq("idempotency_key", key))
}

// LockIntent reads the intent with id under a row lock (call it inside [Transaction]).
func LockIntent(ctx context.Context, id int64) (*PaymentIntent, error) {
	intent, err := firstIntent(ctx, db.Table(Intents).WhereEq("id", id).LockForUpdate())
	if err != nil {
		return nil, err
	}
	if intent == nil {
		return nil, gateway.ErrNotFound("payment intent #" + strconv.FormatInt(id, 10))
	}
	return intent, nil
}

// ClaimIntentPaid records transactionID as the attempt that paid intent id, unless another
// attempt already did (a conditional update, so concurrent attempts can't both win). It reports
// whether this one won.
func ClaimIntentPaid(ctx context.Context, id, transactionID int64) (bool, error) {
	now := Now(ctx)
	n, err := db.Table(Intents).WhereEq("id", id).WhereNull("paid_transaction_id").Update(ctx, db.Values{
		"status":              "paid",
		"paid_transaction_id": transactionID,
		"paid_at":             now,
		"updated_at":          now,
	})
	if err != nil {
		return false, Wrap(err)
	}
	return n > 0, nil
}

// UpdateIntent updates the intent (and its updated_at).
func UpdateIntent(ctx context.Context, id int64, values db.Values) error {
	if values == nil {
		values = db.Values{}
	}
	values["updated_at"] = Now(ctx)
	_, err := db.Table(Intents).WhereEq("id", id).Update(ctx, values)
	return Wrap(err)
}

// StorePlan stores a routing plan on intent id unless one is stored already (the first one
// wins), then reads the intent back.
func StorePlan(ctx context.Context, id int64, plan, rulesHash string, country *string, routingContext string) (*PaymentIntent, error) {
	_, err := db.Table(Intents).WhereEq("id", id).WhereNull("routing_decision").Update(ctx, db.Values{
		"routing_decision": plan,
		"rules_hash":       rulesHash,
		"country":          optional(country),
		"context":          routingContext,
		"updated_at":       Now(ctx),
	})
	if err != nil {
		return nil, Wrap(err)
	}
	return FindIntentID(ctx, id)
}

// IntentAttempts are the attempts of intent id, oldest first.
func IntentAttempts(ctx context.Context, intentID int64) ([]*PaymentTransaction, error) {
	rows, err := db.Table(Transactions).WhereEq("intent_id", intentID).OrderBy("id").Get[transactionRow](ctx)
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

// Quote is an exchange rate locked for an intent (a payment_fx_quotes row).
type Quote struct {
	ID                  int64     `db:"id"`
	TenantID            string    `db:"tenant_id"`
	Reference           string    `db:"reference"`
	IntentID            int64     `db:"intent_id"`
	Generation          int64     `db:"generation"`
	BaseMinor           int64     `db:"base_minor"`
	BaseCurrency        string    `db:"base_currency"`
	PresentmentCurrency string    `db:"presentment_currency"`
	Rate                string    `db:"rate"`
	Per                 string    `db:"per"`
	RateDate            *string   `db:"rate_date"`
	RateProvider        string    `db:"rate_provider"`
	Rounding            string    `db:"rounding"`
	MarkupBps           int64     `db:"markup_bps"`
	ExpiresAt           time.Time `db:"expires_at"`
}

func firstQuote(ctx context.Context, q *db.Query) (*Quote, error) {
	row, err := q.First[Quote](ctx)
	if err != nil {
		if db.IsNotFound(err) {
			return nil, nil
		}
		return nil, Wrap(err)
	}
	return &row, nil
}

// LatestQuote is the newest quote of intent id into currency (nil when there is none).
func LatestQuote(ctx context.Context, tenantID string, intentID int64, currency string) (*Quote, error) {
	return firstQuote(ctx, db.Table(Quotes).WhereEq("tenant_id", tenantID).WhereEq("intent_id", intentID).
		WhereEq("presentment_currency", currency).OrderByDesc("generation"))
}

// InsertQuote stores a quote unless one of the same generation exists (a concurrent request's
// quote wins), then reads the stored one back.
func InsertQuote(ctx context.Context, q Quote) (*Quote, error) {
	now := Now(ctx)
	_, err := db.Table(Quotes).InsertOrIgnore(ctx, db.Values{
		"tenant_id":            q.TenantID,
		"reference":            q.Reference,
		"intent_id":            q.IntentID,
		"generation":           q.Generation,
		"base_minor":           q.BaseMinor,
		"base_currency":        q.BaseCurrency,
		"presentment_currency": q.PresentmentCurrency,
		"rate":                 q.Rate,
		"per":                  q.Per,
		"rate_date":            optional(q.RateDate),
		"rate_provider":        q.RateProvider,
		"rounding":             q.Rounding,
		"markup_bps":           q.MarkupBps,
		"expires_at":           q.ExpiresAt,
		"created_at":           now,
		"updated_at":           now,
	})
	if err != nil {
		return nil, Wrap(err)
	}
	return firstQuote(ctx, db.Table(Quotes).WhereEq("tenant_id", q.TenantID).WhereEq("intent_id", q.IntentID).
		WhereEq("presentment_currency", q.PresentmentCurrency).WhereEq("generation", q.Generation))
}

// SetRefundBase records the base-currency amount of a refund (once).
func SetRefundBase(ctx context.Context, id, baseMinor int64) error {
	_, err := db.Table(Refunds).WhereEq("id", id).WhereNull("base_amount_minor").
		Update(ctx, db.Values{"base_amount_minor": baseMinor})
	return Wrap(err)
}
