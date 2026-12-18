package egypay

// Saved cards: a checkout with the `save_card` option asks the gateway to keep the card; when the
// payment settles with a verified card token (signed webhook or inquiry), egypay stores it
// (payment_saved_cards, token encrypted with the application key, one row per token) for the
// customer (the request's customer id). Later charges go through [Payments.ChargeSavedCard], on
// the gateway that saved the card, with the same checks and events as any payment.

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"strconv"
	"time"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/settings"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// ProviderCustomers is the table of the providers' customer ids kept for your customers.
const ProviderCustomers = "payment_provider_customers"

// extrasState is the manager's application encrypter and payout drivers.
type extrasState struct {
	crypt   *settings.Crypt
	payouts map[string]PayoutGateway
}

// extras is the manager's extras state, created on first use (e.mu must be held for writing).
func (e *Egypay) extrasLocked() *extrasState {
	if e.extras == nil {
		e.extras = &extrasState{payouts: map[string]PayoutGateway{}}
		for _, g := range builtInPayouts() {
			e.extras.payouts[g.Name()] = g
		}
	}
	return e.extras
}

// SetEncrypter sets the encrypter of saved card tokens and payout destinations (the
// application key; nil goes back to APP_KEY from the environment).
func (e *Egypay) SetEncrypter(crypt *settings.Crypt) *Egypay {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.extrasLocked().crypt = crypt
	return e
}

// Encrypter is the application encrypter: the one set with SetEncrypter, else APP_KEY (and
// APP_PREVIOUS_KEYS) from the environment.
func (e *Egypay) Encrypter() (*settings.Crypt, error) {
	e.mu.Lock()
	crypt := e.extrasLocked().crypt
	e.mu.Unlock()
	if crypt != nil {
		return crypt, nil
	}
	return settings.CryptFromEnv()
}

// SavedCard is a card saved for a customer (a payment_saved_cards row). The token is never
// serialized.
type SavedCard struct {
	// ID is the row id.
	ID int64 `db:"id" json:"id"`
	// TenantID is the owner ("" for central).
	TenantID string `db:"tenant_id" json:"tenant_id"`
	// Provider is the gateway that saved it (only it can charge it).
	Provider string `db:"provider" json:"provider"`
	// Customer is the customer id given at checkout.
	Customer string `db:"customer" json:"customer"`
	// Reference is the payment that saved it.
	Reference string `db:"reference" json:"reference"`
	// Status is active or deleted.
	Status string `db:"status" json:"status"`
	// Token is the token, encrypted.
	Token *string `db:"token" json:"-"`
	// TokenHash is the SHA-256 of the token.
	TokenHash *string `db:"token_hash" json:"-"`
	// LastFour are the card's last four digits.
	LastFour *string `db:"last_four" json:"last_four"`
	// Brand is the card's brand.
	Brand *string `db:"brand" json:"brand"`
	// ExpiryMonth is the expiry month.
	ExpiryMonth *int64 `db:"expiry_month" json:"expiry_month"`
	// ExpiryYear is the expiry year.
	ExpiryYear *int64 `db:"expiry_year" json:"expiry_year"`
	// IsDefault marks the customer's default card.
	IsDefault bool `db:"is_default" json:"is_default"`
	// CreatedAt is when it was saved.
	CreatedAt *time.Time `db:"created_at" json:"created_at"`
	// UpdatedAt is when it last changed.
	UpdatedAt *time.Time `db:"updated_at" json:"updated_at"`
	// ProviderCustomer is the provider's customer the instrument belongs to (needed to charge it
	// at Stripe).
	ProviderCustomer *string `db:"provider_customer" json:"provider_customer"`
	// Kind is card, or another saved instrument kind (paypal).
	Kind string `db:"kind" json:"kind"`
}

// GoString keeps the token out of %#v.
func (c SavedCard) GoString() string {
	return "SavedCard{id: " + strconv.FormatInt(c.ID, 10) + ", provider: " + c.Provider + ", customer: " + c.Customer + ", token: [redacted]}"
}

// customerIDOf is the customer id a payment was made for ("" when none).
func customerIDOf(payment *store.PaymentTransaction) string {
	if customer, ok := payment.Customer.(map[string]any); ok {
		if id, ok := customer["id"].(string); ok {
			return id
		}
	}
	return ""
}

func tokenHash(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

// rememberCard stores the card a paid payment saved (inside the settlement transaction, under
// the payment's row lock). Only payments that asked to save the card and name a customer keep
// it; the same token is stored once.
func (p *Payments) rememberCard(ctx context.Context, payment *store.PaymentTransaction, card *gateway.CardToken) error {
	asked, _ := payment.Metadata["egypay_save_card"].(bool)
	customer := customerIDOf(payment)
	if !asked || customer == "" || card.Token == "" {
		return nil
	}
	hash := tokenHash(card.Token)
	known, err := db.Table(store.SavedCards).WhereEq("tenant_id", payment.TenantID).
		WhereEq("provider", payment.Provider).WhereEq("token_hash", hash).Exists(ctx)
	if err != nil {
		return store.Wrap(err)
	}
	if known {
		return nil
	}
	crypt, err := p.e.Encrypter()
	if err != nil {
		return err
	}
	token, err := crypt.EncryptString(card.Token)
	if err != nil {
		return gateway.ErrConfig("cannot encrypt a card token: %v", err)
	}
	now := store.Now(ctx)
	kind := card.Kind
	if kind == "" {
		kind = "card"
	}
	var month, year any
	if card.ExpiryMonth != nil {
		month = int64(*card.ExpiryMonth)
	}
	if card.ExpiryYear != nil {
		year = int64(*card.ExpiryYear)
	}
	if _, err := db.Table(store.SavedCards).InsertOrIgnore(ctx, db.Values{
		"tenant_id":         payment.TenantID,
		"provider":          payment.Provider,
		"customer":          customer,
		"reference":         payment.Reference,
		"status":            "active",
		"token":             token,
		"token_hash":        hash,
		"last_four":         nullable(card.LastFour),
		"brand":             nullable(card.Brand),
		"expiry_month":      month,
		"expiry_year":       year,
		"is_default":        false,
		"provider_customer": nullable(card.ProviderCustomer),
		"kind":              kind,
		"created_at":        now,
		"updated_at":        now,
	}); err != nil {
		return store.Wrap(err)
	}
	if card.ProviderCustomer != nil {
		return rememberProviderCustomer(ctx, payment, *card.ProviderCustomer)
	}
	return nil
}

// rememberProviderCustomer keeps the provider's customer id for one of your customers (the first
// one wins).
func rememberProviderCustomer(ctx context.Context, payment *store.PaymentTransaction, providerCustomer string) error {
	customer := customerIDOf(payment)
	if customer == "" {
		return nil
	}
	now := store.Now(ctx)
	_, err := db.Table(ProviderCustomers).InsertOrIgnore(ctx, db.Values{
		"tenant_id":            payment.TenantID,
		"provider":             payment.Provider,
		"customer":             customer,
		"provider_customer_id": providerCustomer,
		"created_at":           now,
		"updated_at":           now,
	})
	return store.Wrap(err)
}

// knownProviderCustomer is the provider's customer id kept for customer ("" when none).
func knownProviderCustomer(ctx context.Context, tenantID, provider, customer string) (string, error) {
	id, err := db.Table(ProviderCustomers).WhereEq("tenant_id", tenantID).WhereEq("provider", provider).
		WhereEq("customer", customer).Value[string](ctx, "provider_customer_id")
	if err != nil {
		if db.IsNotFound(err) {
			return "", nil
		}
		return "", store.Wrap(err)
	}
	return id, nil
}

// withProviderCustomer gives a provider that keeps customers (Stripe) the one it made for the
// request's customer, unless the request names one.
func withProviderCustomer(ctx context.Context, tenantID, provider string, request *gateway.CheckoutRequest) error {
	if request.Customer.ID == nil || *request.Customer.ID == "" {
		return nil
	}
	if _, ok := request.Options["provider_customer"]; ok {
		return nil
	}
	known, err := knownProviderCustomer(ctx, tenantID, provider, *request.Customer.ID)
	if err != nil || known == "" {
		return err
	}
	if request.Options == nil {
		request.Options = map[string]any{}
	}
	request.Options["provider_customer"] = known
	return nil
}

// savedBy reports whether payment already saved a card.
func savedBy(ctx context.Context, payment *store.PaymentTransaction) (bool, error) {
	ok, err := db.Table(store.SavedCards).WhereEq("tenant_id", payment.TenantID).
		WhereEq("provider", payment.Provider).WhereEq("reference", payment.Reference).Exists(ctx)
	return ok, store.Wrap(err)
}

// keepCard stores the card an update reports for a paid payment (on the transition, or by a
// later inquiry that looked it up): kept once per token. It runs in the settlement transaction.
func (p *Payments) keepCard(ctx context.Context, u update, result applied) error {
	if u.card == nil || result.mismatch || result.payment == nil ||
		u.status != gateway.StatusPaid || result.payment.Status != gateway.StatusPaid {
		return nil
	}
	return p.rememberCard(ctx, result.payment, u.card)
}

// lookUpCard is the best-effort card lookup after a signed paid webhook that carried no card,
// for a payment that asked to save one: the driver's inquiry is where it finds the card. The
// payment settled from the webhook as before; a failed lookup is logged (the next webhook or a
// sync tries again).
func (p *Payments) lookUpCard(ctx context.Context, owner gateway.Owner, event *gateway.WebhookEvent, driver *Driver, result applied) {
	if event.Kind != gateway.WebhookPayment || event.Card != nil || event.Status != gateway.StatusPaid ||
		result.mismatch || result.payment == nil || result.payment.Status != gateway.StatusPaid ||
		result.payment.PaymentRef().SaveCardFor == nil || !driver.Capabilities().Supports(gateway.OpInquire) {
		return
	}
	saved, err := savedBy(p.in(ctx, owner), result.payment)
	if err != nil || saved {
		return
	}
	if _, err := p.syncPayment(ctx, result.payment); err != nil {
		p.e.log().WarnContext(ctx, "egypay saved card lookup failed", "reference", result.payment.Reference, "error", err.Error())
	}
}

// SavedCards are the active cards saved for customer in this scope, newest first.
func (p *Payments) SavedCards(ctx context.Context, customer string) ([]SavedCard, error) {
	owner := p.Owner(ctx)
	rows, err := db.Table(store.SavedCards).WhereEq("tenant_id", owner.Key()).WhereEq("customer", customer).
		WhereEq("status", "active").OrderByDesc("id").Get[SavedCard](p.in(ctx, owner))
	return rows, store.Wrap(err)
}

func (p *Payments) savedCard(ctx context.Context, owner gateway.Owner, id int64) (*SavedCard, error) {
	card, err := db.Table(store.SavedCards).WhereEq("tenant_id", owner.Key()).WhereEq("id", id).
		WhereEq("status", "active").First[SavedCard](p.in(ctx, owner))
	if err != nil {
		if db.IsNotFound(err) {
			return nil, gateway.ErrNotFound("saved card #" + strconv.FormatInt(id, 10))
		}
		return nil, store.Wrap(err)
	}
	return &card, nil
}

// DeleteSavedCard forgets a saved card (the token is erased).
func (p *Payments) DeleteSavedCard(ctx context.Context, id int64) error {
	owner := p.Owner(ctx)
	card, err := p.savedCard(ctx, owner, id)
	if err != nil {
		return err
	}
	sctx := p.in(ctx, owner)
	_, err = db.Table(store.SavedCards).WhereEq("id", card.ID).Update(sctx, db.Values{
		"status": "deleted", "token": nil, "updated_at": store.Now(sctx),
	})
	return store.Wrap(err)
}

// ChargeSavedCard charges saved card cardID; the request's customer id must be the card's
// customer. It runs on the gateway that saved the card and is stored like any checkout.
// Errors: not_found, invalid_request (another customer's card), unsupported, provider and
// database errors.
func (p *Payments) ChargeSavedCard(ctx context.Context, cardID int64, request *gateway.CheckoutRequest) (*StartedPayment, error) {
	owner := p.Owner(ctx)
	card, err := p.savedCard(ctx, owner, cardID)
	if err != nil {
		return nil, err
	}
	if request.Customer.ID == nil || *request.Customer.ID != card.Customer {
		return nil, gateway.ErrInvalidRequest("the card belongs to another customer")
	}
	crypt, err := p.e.Encrypter()
	if err != nil {
		return nil, err
	}
	stored := ""
	if card.Token != nil {
		stored = *card.Token
	}
	token, err := crypt.DecryptString(stored)
	if err != nil {
		return nil, gateway.ErrConfig("cannot decrypt a card token: %v", err)
	}
	instrument := gateway.NewCardToken(token)
	instrument.Kind = card.Kind
	instrument.ProviderCustomer = card.ProviderCustomer
	instrument.LastFour = card.LastFour
	instrument.Brand = card.Brand
	return p.start(ctx, owner, card.Provider, request, instrument)
}
