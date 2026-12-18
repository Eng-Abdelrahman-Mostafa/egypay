// Package fake is an in-memory driver for tests: checkouts redirect to
// https://fake.egypay.test/checkout/<reference>, webhooks are signed with HMAC-SHA256 of the
// body in the x-egypay-fake-signature header, and every call is recorded so tests can assert
// on it. Failures can be scripted with FailNext and FailCheckouts.
package fake

import (
	"context"
	"fmt"
	"strings"
	"sync"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

// SignatureHeader carries a fake webhook's signature.
const SignatureHeader = "x-egypay-fake-signature"

// TestSecret is the webhook secret of [Config].
const TestSecret = "egypay-fake-webhook-secret"

// Refund is a refund the fake made.
type Refund struct {
	Reference string
	Amount    gateway.Money
}

// SavedCardCharge is a charge of a saved card.
type SavedCardCharge struct{ Reference, Token string }

type state struct {
	statuses      map[string]gateway.Status
	amounts       map[string]gateway.Money
	checkouts     []gateway.CheckoutRequest
	refunds       []Refund
	voids         []string
	inquiries     []string
	failNext      error
	failCheckouts error
	cards         map[string]*gateway.CardToken
	charges       []SavedCardCharge
}

// Gateway is the fake driver. Its zero value isn't usable: use New. Copies share state.
type Gateway struct {
	gateway.Base
	mu *sync.Mutex
	s  *state
}

// New is a fake driver with empty state.
func New() *Gateway {
	return &Gateway{
		Base: gateway.Base{DriverName: "fake"},
		mu:   &sync.Mutex{},
		s: &state{statuses: map[string]gateway.Status{}, amounts: map[string]gateway.Money{},
			cards: map[string]*gateway.CardToken{}},
	}
}

// Config is the fake driver's configuration with the test secret.
func Config() *gateway.DriverConfig {
	return gateway.NewDriverConfig("fake").Credential("secret", TestSecret)
}

func (g *Gateway) lock() func() { g.mu.Lock(); return g.mu.Unlock }

// SetStatus sets what Inquire reports for reference.
func (g *Gateway) SetStatus(reference string, status gateway.Status) {
	defer g.lock()()
	g.s.statuses[reference] = status
}

// SetAmount sets the amount Inquire reports for reference.
func (g *Gateway) SetAmount(reference string, amount gateway.Money) {
	defer g.lock()()
	g.s.amounts[reference] = amount
}

// FailNext makes the next provider call fail with err.
func (g *Gateway) FailNext(err error) {
	defer g.lock()()
	g.s.failNext = err
}

// FailCheckouts makes every checkout fail with err until ClearCheckoutFailures.
func (g *Gateway) FailCheckouts(err error) {
	defer g.lock()()
	g.s.failCheckouts = err
}

// ClearCheckoutFailures stops FailCheckouts.
func (g *Gateway) ClearCheckoutFailures() {
	defer g.lock()()
	g.s.failCheckouts = nil
}

// SavedCardCharges are the saved-card charges made.
func (g *Gateway) SavedCardCharges() []SavedCardCharge {
	defer g.lock()()
	return append([]SavedCardCharge(nil), g.s.charges...)
}

// TokenFor is the card token a saving checkout of reference stores.
func TokenFor(reference string) string { return "tok_" + reference }

func (g *Gateway) takeFailure() error {
	defer g.lock()()
	err := g.s.failNext
	g.s.failNext = nil
	return err
}

// RecordRefund records a refund as if the fake had made it.
func (g *Gateway) RecordRefund(reference string, amount gateway.Money) {
	defer g.lock()()
	g.s.refunds = append(g.s.refunds, Refund{reference, amount})
}

// Checkouts are the checkout requests made.
func (g *Gateway) Checkouts() []gateway.CheckoutRequest {
	defer g.lock()()
	return append([]gateway.CheckoutRequest(nil), g.s.checkouts...)
}

// Refunds are the refunds made.
func (g *Gateway) Refunds() []Refund {
	defer g.lock()()
	return append([]Refund(nil), g.s.refunds...)
}

// Voids are the references voided.
func (g *Gateway) Voids() []string {
	defer g.lock()()
	return append([]string(nil), g.s.voids...)
}

// Inquiries are the references inquired.
func (g *Gateway) Inquiries() []string {
	defer g.lock()()
	return append([]string(nil), g.s.inquiries...)
}

// Webhook is a request carrying payload signed with secret.
func Webhook(secret string, payload any) *gateway.IncomingRequest {
	body := gateway.MustJSON(payload)
	sig := signature.HMACSHA256Hex([]byte(secret), body)
	return gateway.PostRequest(body).WithHeader("content-type", "application/json").WithHeader(SignatureHeader, sig)
}

// PaidWebhook is a signed `paid` webhook for reference.
func PaidWebhook(reference string, amount gateway.Money) *gateway.IncomingRequest {
	return Webhook(TestSecret, map[string]any{
		"event_id":       "evt_" + reference + "_paid",
		"reference":      reference,
		"transaction_id": "txn_" + reference,
		"status":         "paid",
		"amount_minor":   amount.Minor,
		"currency":       amount.Currency.Code(),
	})
}

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{Secrets: []string{"secret"}, Options: []string{}, Required: []string{"secret"}}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund, gateway.OpVoid,
			gateway.OpCapture, gateway.OpCancel, gateway.OpWebhook, gateway.OpReturn, gateway.OpChargeSavedCard},
		Methods:                []string{"card", "wallet", "fawry_reference", "kiosk", "bnpl", "meeza"},
		SignatureCoversOutcome: true,
		PartialRefunds:         true,
		Currencies:             gateway.NewCurrencyFacts(),
	}
}

// Checkout records the request and redirects to the fake checkout page (or a reference code
// for reference-code methods).
func (g *Gateway) Checkout(_ context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	if err := request.Validate(); err != nil {
		return nil, err
	}
	g.mu.Lock()
	failing := g.s.failCheckouts
	g.mu.Unlock()
	if failing != nil {
		return nil, failing
	}
	if err := g.takeFailure(); err != nil {
		return nil, err
	}
	g.mu.Lock()
	g.s.checkouts = append(g.s.checkouts, *request)
	save := false
	if v, ok := request.Options["save_card"]; ok {
		save = v == true || v == "true"
	}
	if save {
		card := gateway.NewCardToken(TokenFor(request.Reference))
		card.LastFour = gateway.Ptr("4242")
		card.Brand = gateway.Ptr("visa")
		g.s.cards[request.Reference] = card
	}
	if _, ok := g.s.amounts[request.Reference]; !ok {
		g.s.amounts[request.Reference] = request.Amount
	}
	g.mu.Unlock()
	action := gateway.Redirect("https://fake.egypay.test/checkout/" + request.Reference)
	if method, ok := request.PrimaryMethod(); ok && method.IsReferenceCode() {
		network := "fawry"
		if method.Type == gateway.MethodKiosk {
			network = "kiosk"
		}
		action = gateway.ReferenceCode(fmt.Sprintf("9%08d", len(request.Reference)*1000+7), network, nil, nil)
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: gateway.Ptr("fake_" + request.Reference),
		Status:            gateway.StatusPending,
		Action:            action,
		Amount:            request.Amount,
		RawRequest:        gateway.ToValue(request),
		RawResponse:       map[string]any{"id": "fake_" + request.Reference},
	}, nil
}

// Inquire reports the scripted status (pending by default), with the fake's refunds applied.
func (g *Gateway) Inquire(_ context.Context, _ *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	if err := g.takeFailure(); err != nil {
		return nil, err
	}
	g.mu.Lock()
	g.s.inquiries = append(g.s.inquiries, payment.Reference)
	status, ok := g.s.statuses[payment.Reference]
	if !ok {
		status = gateway.StatusPending
	}
	amount, ok := g.s.amounts[payment.Reference]
	if !ok {
		amount = payment.Amount
	}
	var refunded int64
	for _, r := range g.s.refunds {
		if r.Reference == payment.Reference {
			refunded += r.Amount.Minor
		}
	}
	card := g.s.cards[payment.Reference]
	g.mu.Unlock()
	if refunded > 0 && status.IsPaid() {
		if refunded >= amount.Minor {
			status = gateway.StatusRefunded
		} else {
			status = gateway.StatusPartiallyRefunded
		}
	}
	inquiry := gateway.NewInquiry(status, string(status))
	if status.IsPaid() && card != nil {
		c := *card
		inquiry.Card = &c
	}
	if refunded > 0 {
		m := gateway.NewMoney(refunded, amount.Currency)
		inquiry.Refunded = &m
	}
	inquiry.Reference = gateway.Ptr(payment.Reference)
	inquiry.ProviderReference = gateway.Ptr("fake_" + payment.Reference)
	inquiry.TransactionID = gateway.Ptr("txn_" + payment.Reference)
	inquiry.Amount = &amount
	inquiry.Raw = map[string]any{"status": string(status)}
	return inquiry, nil
}

// ChargeSaved charges a token made by a saving checkout (tok_...): the payment is paid at once.
func (g *Gateway) ChargeSaved(_ context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest, card *gateway.CardToken) (*gateway.Checkout, error) {
	if err := g.takeFailure(); err != nil {
		return nil, err
	}
	if !strings.HasPrefix(card.Token, "tok_") {
		return nil, gateway.ErrProvider(config.Name, 422, "invalid_token", "unknown card token")
	}
	g.mu.Lock()
	g.s.charges = append(g.s.charges, SavedCardCharge{request.Reference, card.Token})
	g.s.checkouts = append(g.s.checkouts, *request)
	g.s.amounts[request.Reference] = request.Amount
	g.s.statuses[request.Reference] = gateway.StatusPaid
	g.mu.Unlock()
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: gateway.Ptr("fake_" + request.Reference),
		Status:            gateway.StatusPaid,
		Action:            gateway.AwaitApproval("saved_card", nil),
		Amount:            request.Amount,
		RawRequest:        map[string]any{"reference": request.Reference, "token": gateway.Redacted},
		RawResponse:       map[string]any{"status": "paid"},
	}, nil
}

// Refund records the refund.
func (g *Gateway) Refund(_ context.Context, _ *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	if err := g.takeFailure(); err != nil {
		return nil, err
	}
	g.RecordRefund(payment.Reference, request.Amount)
	return &gateway.OperationResult{Status: gateway.OperationSucceeded,
		ProviderID: gateway.Ptr("fake_refund_" + request.RefundReference), Amount: request.Amount,
		Raw: map[string]any{"refunded": request.Amount.Minor}}, nil
}

// Void records the void.
func (g *Gateway) Void(_ context.Context, _ *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	if err := g.takeFailure(); err != nil {
		return nil, err
	}
	g.mu.Lock()
	g.s.voids = append(g.s.voids, payment.Reference)
	g.mu.Unlock()
	return &gateway.OperationResult{Status: gateway.OperationSucceeded,
		ProviderID: gateway.Ptr("fake_void_" + payment.Reference), Amount: payment.Amount,
		Raw: map[string]any{"voided": true}}, nil
}

// Capture captures amount.
func (g *Gateway) Capture(_ context.Context, _ *gateway.DriverConfig, payment *gateway.PaymentRef, amount gateway.Money) (*gateway.OperationResult, error) {
	if err := g.takeFailure(); err != nil {
		return nil, err
	}
	return &gateway.OperationResult{Status: gateway.OperationSucceeded,
		ProviderID: gateway.Ptr("fake_capture_" + payment.Reference), Amount: amount,
		Raw: map[string]any{"captured": amount.Minor}}, nil
}

// Cancel marks the payment cancelled at the fake.
func (g *Gateway) Cancel(_ context.Context, _ *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	if err := g.takeFailure(); err != nil {
		return nil, err
	}
	g.SetStatus(payment.Reference, gateway.StatusCancelled)
	return &gateway.OperationResult{Status: gateway.OperationSucceeded, Amount: payment.Amount,
		Raw: map[string]any{"cancelled": true}}, nil
}

// ParseWebhook verifies the HMAC-SHA256 signature and reads the event.
func (g *Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	secret, err := config.Secret("secret")
	if err != nil {
		return nil, err
	}
	received, ok := request.Header(SignatureHeader)
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	if !signature.HexEq(signature.HMACSHA256Hex([]byte(secret), request.Body), received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	payload, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	field := func(key string) *string {
		if s, ok := gateway.Pointer(payload, "/"+key); ok {
			if t, ok := s.(string); ok {
				return &t
			}
		}
		return nil
	}
	raw := field("status")
	if raw == nil {
		return nil, gateway.ErrDecode(config.Name, "`status` is missing")
	}
	status, err := gateway.ParseStatus(*raw)
	if err != nil {
		return nil, err
	}
	currency := gateway.EGP
	if code := field("currency"); code != nil {
		if currency, err = gateway.ParseCurrency(*code); err != nil {
			return nil, err
		}
	}
	key := signature.SHA256Hex(request.Body)
	if id := field("event_id"); id != nil {
		key = *id
	}
	event := gateway.NewWebhookEvent(config.Name, status, string(status), key)
	if kind := field("kind"); kind != nil {
		switch *kind {
		case "refund":
			event.Kind = gateway.WebhookRefund
		case "void":
			event.Kind = gateway.WebhookVoid
		}
	}
	event.Reference = field("reference")
	event.TransactionID = field("transaction_id")
	if event.Reference != nil {
		event.ProviderReference = gateway.Ptr("fake_" + *event.Reference)
	}
	if v, ok := gateway.Pointer(payload, "/amount_minor"); ok {
		if n, ok := v.(interface{ Int64() (int64, error) }); ok {
			if minor, err := n.Int64(); err == nil {
				m := gateway.NewMoney(minor, currency)
				event.Amount = &m
			}
		}
	}
	if token := field("card_token"); token != nil {
		card := gateway.NewCardToken(*token)
		card.LastFour = field("card_last_four")
		card.Brand = field("card_brand")
		event.Card = card
	}
	event.Raw = gateway.RedactedValue(payload, config.SecretValues())
	return event, nil
}

// VerifyReturn reads the reference; the fake doesn't sign returns.
func (g *Gateway) VerifyReturn(_ context.Context, _ *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	out := &gateway.ReturnOutcome{}
	if r, ok := request.Fields()["reference"]; ok {
		out.Reference = &r
	}
	return out, nil
}
