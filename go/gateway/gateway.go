// Package gateway is egypay's provider interface and the types every driver and the payments
// layer share: money, statuses, methods, checkouts, inquiries, webhooks, errors, driver configs
// and the provider HTTP client. It holds no state and never touches the database.
package gateway

import (
	"context"
	"net/url"
	"slices"
	"sort"
	"strings"
)

// ConfigKeys are the credential and option keys a driver reads (EGYPAY_<GATEWAY>_<KEY>).
type ConfigKeys struct {
	Secrets  []string
	Options  []string
	Required []string
}

// Missing lists the required keys config lacks.
func (k ConfigKeys) Missing(config *DriverConfig) []string {
	var out []string
	for _, key := range k.Required {
		if slices.Contains(k.Secrets, key) {
			if _, err := config.Secret(key); err != nil {
				out = append(out, key)
			}
		} else if _, ok := config.Get(key); !ok {
			out = append(out, key)
		}
	}
	return out
}

// CurrencyFacts is what a provider documents about currencies.
type CurrencyFacts struct {
	// Currencies it takes (nil: not stated).
	Currencies []string `json:"currencies"`
	// Minimums is the documented minimum charge per currency, in minor units.
	Minimums map[string]int64 `json:"minimums"`
	// Granularity: amounts must be a multiple of the step (minor units).
	Granularity map[string]int64 `json:"granularity"`
	// MethodCurrencies restricts methods to some currencies.
	MethodCurrencies map[string][]string `json:"method_currencies"`
}

// NewCurrencyFacts lists the currencies.
func NewCurrencyFacts(currencies ...string) CurrencyFacts {
	return CurrencyFacts{Currencies: currencies}
}

// Minimum adds a documented minimum.
func (f CurrencyFacts) Minimum(currency string, minor int64) CurrencyFacts {
	if f.Minimums == nil {
		f.Minimums = map[string]int64{}
	}
	f.Minimums[currency] = minor
	return f
}

// Step adds an amount step.
func (f CurrencyFacts) Step(currency string, minor int64) CurrencyFacts {
	if f.Granularity == nil {
		f.Granularity = map[string]int64{}
	}
	f.Granularity[currency] = minor
	return f
}

// MethodIn restricts a method to some currencies.
func (f CurrencyFacts) MethodIn(method string, currencies ...string) CurrencyFacts {
	if f.MethodCurrencies == nil {
		f.MethodCurrencies = map[string][]string{}
	}
	f.MethodCurrencies[method] = currencies
	return f
}

// MarshalJSON writes empty maps as {}.
func (f CurrencyFacts) MarshalJSON() ([]byte, error) {
	out := map[string]any{"currencies": f.Currencies}
	minimums, steps, methods := f.Minimums, f.Granularity, f.MethodCurrencies
	if minimums == nil {
		minimums = map[string]int64{}
	}
	if steps == nil {
		steps = map[string]int64{}
	}
	if methods == nil {
		methods = map[string][]string{}
	}
	out["minimums"], out["granularity"], out["method_currencies"] = minimums, steps, methods
	return MustJSON(out), nil
}

// Capabilities is what a driver can do.
type Capabilities struct {
	// Operations with a provider API.
	Operations []Operation `json:"operations"`
	// Methods the provider offers (kinds).
	Methods []string `json:"methods"`
	// SignatureCoversOutcome: the webhook signature covers status and amount. When false, a
	// verified webhook only locates the payment and an inquiry decides.
	SignatureCoversOutcome bool `json:"signature_covers_outcome"`
	// SignedTimestamp: webhooks carry a signed timestamp checked against the tolerance.
	SignedTimestamp bool `json:"signed_timestamp"`
	// PartialRefunds: refunds may be partial.
	PartialRefunds bool `json:"partial_refunds"`
	// Currencies, minimums and steps the provider documents.
	Currencies CurrencyFacts `json:"currencies"`
}

// Supports reports an operation with a provider API.
func (c Capabilities) Supports(op Operation) bool { return slices.Contains(c.Operations, op) }

// PaymentRef identifies an existing payment for inquiries, refunds and voids.
type PaymentRef struct {
	Reference         string  `json:"reference"`
	ProviderReference *string `json:"provider_reference"`
	TransactionID     *string `json:"transaction_id"`
	Amount            Money   `json:"amount"`
	// SaveCardFor is the customer the card should be saved for, when the payment asked.
	SaveCardFor *string `json:"save_card_for"`
}

// RequireProviderReference is the provider's payment id, or invalid_request.
func (p *PaymentRef) RequireProviderReference(driver string) (string, error) {
	if p.ProviderReference == nil {
		return "", ErrInvalidRequest("`%s` needs the provider's payment id for `%s`", driver, p.Reference)
	}
	return *p.ProviderReference, nil
}

// RequireTransactionID is the provider's transaction id, or invalid_request.
func (p *PaymentRef) RequireTransactionID(driver string) (string, error) {
	if p.TransactionID == nil {
		return "", ErrInvalidRequest("`%s` needs the provider's transaction id for `%s`; inquire the payment first", driver, p.Reference)
	}
	return *p.TransactionID, nil
}

// Completion is a step the merchant takes before a payer-approved payment is paid.
type Completion string

// CompletionCapture captures the approved order.
const CompletionCapture Completion = "capture"

// CardToken is a card (or other instrument) a provider saved for later charges.
type CardToken struct {
	// Token is the provider's token; a secret, stored encrypted.
	Token       string  `json:"token"`
	LastFour    *string `json:"last_four"`
	Brand       *string `json:"brand"`
	ExpiryMonth *int    `json:"expiry_month"`
	ExpiryYear  *int    `json:"expiry_year"`
	// ProviderCustomer the instrument belongs to (Stripe cus_..., a PayPal vault customer).
	ProviderCustomer *string `json:"provider_customer"`
	// Kind is card or another instrument kind (paypal).
	Kind string `json:"kind"`
}

// NewCardToken is a card token with nothing else known.
func NewCardToken(token string) *CardToken { return &CardToken{Token: token, Kind: "card"} }

// UnmarshalJSON defaults the kind to card.
func (c *CardToken) UnmarshalJSON(data []byte) error {
	type plain CardToken
	var p plain
	if err := UnmarshalJSON(data, &p); err != nil {
		return err
	}
	*c = CardToken(p)
	if c.Kind == "" {
		c.Kind = "card"
	}
	return nil
}

// GoString hides the token.
func (c CardToken) GoString() string { return "CardToken{token: [redacted], kind: " + c.Kind + "}" }

// Inquiry is the provider's view of a payment.
type Inquiry struct {
	Status            Status      `json:"status"`
	RawStatus         string      `json:"raw_status"`
	Reference         *string     `json:"reference"`
	ProviderReference *string     `json:"provider_reference"`
	TransactionID     *string     `json:"transaction_id"`
	Amount            *Money      `json:"amount"`
	Refunded          *Money      `json:"refunded"`
	Method            *Method     `json:"method"`
	Card              *CardToken  `json:"card"`
	Completion        *Completion `json:"completion"`
	PayerCountry      *string     `json:"payer_country"`
	// Settled is what the merchant receives in the settlement currency, when reported.
	Settled *Money `json:"settled"`
	// CustomerPaid is what the customer paid in their own currency (informational).
	CustomerPaid *Money `json:"customer_paid"`
	// Raw is the provider's response, redacted.
	Raw any `json:"raw"`
}

// NewInquiry is an inquiry with a status and nothing else.
func NewInquiry(status Status, rawStatus string) *Inquiry {
	return &Inquiry{Status: status, RawStatus: rawStatus}
}

// RefundRequest is a refund (or void, or capture) request.
type RefundRequest struct {
	Amount Money   `json:"amount"`
	Reason *string `json:"reason"`
	// RefundReference is the refund's idempotency key, unique per payment.
	RefundReference string `json:"refund_reference"`
}

// NewRefundRequest refunds amount with a fresh ref_ reference.
func NewRefundRequest(amount Money) *RefundRequest {
	return &RefundRequest{Amount: amount, RefundReference: "ref_" + RandomToken(24)}
}

// OperationStatus is the outcome of a refund, void or capture call.
type OperationStatus string

// The outcomes.
const (
	OperationSucceeded OperationStatus = "succeeded"
	OperationPending   OperationStatus = "pending"
	OperationFailed    OperationStatus = "failed"
)

// OperationResult is what the provider said about a refund, void or capture.
type OperationResult struct {
	Status     OperationStatus `json:"status"`
	ProviderID *string         `json:"provider_id"`
	Amount     Money           `json:"amount"`
	Raw        any             `json:"raw"`
}

// QueryPair is one query parameter.
type QueryPair struct{ Name, Value string }

// IncomingRequest is an HTTP request a provider sent: method, lower-cased headers, query pairs
// in order and the raw body bytes (signatures are computed over those exact bytes).
type IncomingRequest struct {
	Method  string
	Headers map[string]string
	Query   []QueryPair
	Body    []byte
}

// PostRequest is a POST with a body.
func PostRequest(body []byte) *IncomingRequest {
	return &IncomingRequest{Method: "POST", Headers: map[string]string{}, Body: body}
}

// GetRequest is a GET with a query string ("a=1&b=2").
func GetRequest(query string) *IncomingRequest {
	r := &IncomingRequest{Method: "GET", Headers: map[string]string{}}
	r.Query = ParseForm(strings.TrimPrefix(query, "?"))
	return r
}

// WithHeader adds a header (name lower-cased).
func (r *IncomingRequest) WithHeader(name, value string) *IncomingRequest {
	if r.Headers == nil {
		r.Headers = map[string]string{}
	}
	r.Headers[strings.ToLower(name)] = value
	return r
}

// WithQuery adds a query parameter.
func (r *IncomingRequest) WithQuery(name, value string) *IncomingRequest {
	r.Query = append(r.Query, QueryPair{name, value})
	return r
}

// Header is a header value.
func (r *IncomingRequest) Header(name string) (string, bool) {
	v, ok := r.Headers[strings.ToLower(name)]
	return v, ok
}

// QueryValue is the first query parameter with this name.
func (r *IncomingRequest) QueryValue(name string) (string, bool) {
	for _, p := range r.Query {
		if p.Name == name {
			return p.Value, true
		}
	}
	return "", false
}

// JSON parses the body as JSON (decode error when it isn't).
func (r *IncomingRequest) JSON(driver string) (any, error) {
	v, err := DecodeJSON(r.Body)
	if err != nil {
		return nil, ErrDecode(driver, "the callback body is not JSON: "+err.Error())
	}
	return v, nil
}

// Form parses the body as a URL-encoded form, in order.
func (r *IncomingRequest) Form() []QueryPair { return ParseForm(string(r.Body)) }

// Fields are a callback's fields that may come as JSON, a form or a query string: JSON object
// fields (strings kept, other values as JSON text), else form fields (POST), else the query.
func (r *IncomingRequest) Fields() map[string]string {
	if v, err := DecodeJSON(r.Body); err == nil {
		if m, ok := v.(map[string]any); ok {
			out := make(map[string]string, len(m))
			for k, val := range m {
				out[k] = ValueText(val)
			}
			return out
		}
	}
	out := map[string]string{}
	if form := r.Form(); len(form) > 0 && strings.EqualFold(r.Method, "POST") {
		for _, p := range form {
			out[p.Name] = p.Value
		}
		return out
	}
	for _, p := range r.Query {
		out[p.Name] = p.Value
	}
	return out
}

// ParseForm decodes application/x-www-form-urlencoded pairs in order ('+' is a space; bad
// escapes are kept as is, like the WHATWG parser).
func ParseForm(text string) []QueryPair {
	var out []QueryPair
	for _, part := range strings.Split(text, "&") {
		if part == "" {
			continue
		}
		name, value, _ := strings.Cut(part, "=")
		out = append(out, QueryPair{formDecode(name), formDecode(value)})
	}
	return out
}

func formDecode(s string) string {
	s = strings.ReplaceAll(s, "+", " ")
	if v, err := url.PathUnescape(s); err == nil {
		return v
	}
	var out strings.Builder
	for i := 0; i < len(s); i++ {
		if s[i] == '%' && i+2 < len(s) && isHex(s[i+1]) && isHex(s[i+2]) {
			v, _ := url.PathUnescape(s[i : i+3])
			out.WriteString(v)
			i += 2
			continue
		}
		out.WriteByte(s[i])
	}
	return out.String()
}

func isHex(c byte) bool {
	return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F'
}

// EncodeForm encodes ordered pairs as application/x-www-form-urlencoded (spaces as '+').
func EncodeForm(pairs []QueryPair) string {
	parts := make([]string, len(pairs))
	for i, p := range pairs {
		parts[i] = formEncode(p.Name) + "=" + formEncode(p.Value)
	}
	return strings.Join(parts, "&")
}

func formEncode(s string) string {
	var out strings.Builder
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch {
		case c >= 'a' && c <= 'z', c >= 'A' && c <= 'Z', c >= '0' && c <= '9', c == '-', c == '.', c == '_', c == '*':
			out.WriteByte(c)
		case c == ' ':
			out.WriteByte('+')
		default:
			out.WriteString("%" + strings.ToUpper(hexByte(c)))
		}
	}
	return out.String()
}

func hexByte(c byte) string {
	const digits = "0123456789abcdef"
	return string([]byte{digits[c>>4], digits[c&15]})
}

// WebhookKind is what a webhook is about.
type WebhookKind string

// The webhook kinds.
const (
	WebhookPayment WebhookKind = "payment"
	WebhookRefund  WebhookKind = "refund"
	WebhookVoid    WebhookKind = "void"
	WebhookDispute WebhookKind = "dispute"
)

// Dispute is a dispute, chargeback or reversal.
type Dispute struct {
	ID     string  `json:"id"`
	State  string  `json:"state"`
	Reason *string `json:"reason"`
}

// WebhookEvent is a verified webhook, normalised.
type WebhookEvent struct {
	Provider          string      `json:"provider"`
	Kind              WebhookKind `json:"kind"`
	Reference         *string     `json:"reference"`
	ProviderReference *string     `json:"provider_reference"`
	TransactionID     *string     `json:"transaction_id"`
	Status            Status      `json:"status"`
	RawStatus         string      `json:"raw_status"`
	// Amount reported (for a refund: the refunded amount).
	Amount *Money  `json:"amount"`
	Method *Method `json:"method"`
	// EventKey is unique to this event at this provider; replays share it.
	EventKey string `json:"event_key"`
	// SignedAt is the signed timestamp (Unix seconds), when the provider signs one.
	SignedAt     *int64      `json:"signed_at"`
	Card         *CardToken  `json:"card"`
	Completion   *Completion `json:"completion"`
	PayerCountry *string     `json:"payer_country"`
	Dispute      *Dispute    `json:"dispute"`
	Raw          any         `json:"raw"`
}

// NewWebhookEvent is an event with the required fields (kind payment).
func NewWebhookEvent(provider string, status Status, rawStatus, eventKey string) *WebhookEvent {
	return &WebhookEvent{Provider: provider, Kind: WebhookPayment, Status: status,
		RawStatus: rawStatus, EventKey: eventKey}
}

// ProviderMethod is a method the provider lists for an amount, with its customer charge.
type ProviderMethod struct {
	Method        Method  `json:"method"`
	Code          string  `json:"code"`
	Label         string  `json:"label"`
	ServiceCharge Money   `json:"service_charge"`
	Total         Money   `json:"total"`
	ImageURL      *string `json:"image_url"`
}

// ReturnOutcome is a browser return after verification where the provider signs it.
type ReturnOutcome struct {
	Reference         *string `json:"reference"`
	ProviderReference *string `json:"provider_reference"`
	// Verified: the provider signed the return and the signature was valid.
	Verified bool `json:"verified"`
}

// WebhookAck is the HTTP response a provider expects after a webhook.
type WebhookAck struct {
	Status      int
	ContentType string
	Body        string
}

// DefaultWebhookAck is 200 {"received":true}.
func DefaultWebhookAck() WebhookAck {
	return WebhookAck{Status: 200, ContentType: "application/json", Body: `{"received":true}`}
}

// Gateway is a payment provider. Every operation exists on every driver; one the provider has
// no API for returns unsupported (embed Base for those defaults). Drivers are stateless: the
// resolved config is passed to every call, so one driver serves every tenant.
type Gateway interface {
	// Name is the driver name (paymob, fawry, ...).
	Name() string
	// ConfigKeys are the credentials and options it reads.
	ConfigKeys() ConfigKeys
	// Capabilities is what it can do.
	Capabilities() Capabilities
	// Checkout starts a payment.
	Checkout(ctx context.Context, config *DriverConfig, request *CheckoutRequest) (*Checkout, error)
	// Inquire asks the provider for a payment's current state.
	Inquire(ctx context.Context, config *DriverConfig, payment *PaymentRef) (*Inquiry, error)
	// Refund refunds part or all of a paid payment.
	Refund(ctx context.Context, config *DriverConfig, payment *PaymentRef, request *RefundRequest) (*OperationResult, error)
	// Void voids an authorised or same-day payment.
	Void(ctx context.Context, config *DriverConfig, payment *PaymentRef) (*OperationResult, error)
	// Capture captures an authorised payment.
	Capture(ctx context.Context, config *DriverConfig, payment *PaymentRef, amount Money) (*OperationResult, error)
	// Cancel cancels an unpaid reference code or order.
	Cancel(ctx context.Context, config *DriverConfig, payment *PaymentRef) (*OperationResult, error)
	// ChargeSaved charges a saved instrument (a new attempt; may still need 3-D Secure).
	ChargeSaved(ctx context.Context, config *DriverConfig, request *CheckoutRequest, card *CardToken) (*Checkout, error)
	// Complete completes a payer-approved payment (PayPal: capture the approved order), with
	// a deterministic idempotency key; returns the provider's view afterwards.
	Complete(ctx context.Context, config *DriverConfig, payment *PaymentRef) (*Inquiry, error)
	// ProviderMethods lists the methods the provider itself offers for amount (empty when it
	// has no such call).
	ProviderMethods(ctx context.Context, config *DriverConfig, amount Money) ([]ProviderMethod, error)
	// ParseWebhook verifies a webhook's signature over the raw request and normalises it. It
	// fails closed: missing_signature, invalid_signature, stale_callback, not_configured.
	ParseWebhook(ctx context.Context, config *DriverConfig, request *IncomingRequest) (*WebhookEvent, error)
	// ClaimsWebhook is a cheap pre-filter for the single callback URL: whether the request
	// carries this provider's signature headers at all. Never a reason to accept.
	ClaimsWebhook(request *IncomingRequest) bool
	// WebhookTolerance is the default maximum age, in seconds, of a signed timestamp (0: not
	// checked unless configured).
	WebhookTolerance() uint64
	// VerifyReturn reads a browser return, verifying it where the provider signs returns.
	VerifyReturn(ctx context.Context, config *DriverConfig, request *IncomingRequest) (*ReturnOutcome, error)
	// WebhookAck is the response the provider expects after a webhook.
	WebhookAck() WebhookAck
}

// AsyncVerifier is implemented by drivers that verify webhooks with I/O (PayPal fetches its
// signing certificate through keys). A key that can't be fetched is an http error.
type AsyncVerifier interface {
	VerifyWebhook(ctx context.Context, config *DriverConfig, request *IncomingRequest, keys KeyStore) (*WebhookEvent, error)
}

// VerifyWebhook verifies a webhook with the driver's asynchronous verifier when it has one,
// else ParseWebhook.
func VerifyWebhook(ctx context.Context, g Gateway, config *DriverConfig, request *IncomingRequest, keys KeyStore) (*WebhookEvent, error) {
	if v, ok := g.(AsyncVerifier); ok {
		return v.VerifyWebhook(ctx, config, request, keys)
	}
	return g.ParseWebhook(ctx, config, request)
}

// Base gives a driver the defaults of the optional operations. Embed it and set DriverName.
type Base struct{ DriverName string }

// Name is the driver name.
func (b Base) Name() string { return b.DriverName }

// Refund is unsupported.
func (b Base) Refund(context.Context, *DriverConfig, *PaymentRef, *RefundRequest) (*OperationResult, error) {
	return nil, ErrUnsupported(b.DriverName, OpRefund)
}

// Void is unsupported.
func (b Base) Void(context.Context, *DriverConfig, *PaymentRef) (*OperationResult, error) {
	return nil, ErrUnsupported(b.DriverName, OpVoid)
}

// Capture is unsupported.
func (b Base) Capture(context.Context, *DriverConfig, *PaymentRef, Money) (*OperationResult, error) {
	return nil, ErrUnsupported(b.DriverName, OpCapture)
}

// Cancel is unsupported.
func (b Base) Cancel(context.Context, *DriverConfig, *PaymentRef) (*OperationResult, error) {
	return nil, ErrUnsupported(b.DriverName, OpCancel)
}

// ChargeSaved is unsupported.
func (b Base) ChargeSaved(context.Context, *DriverConfig, *CheckoutRequest, *CardToken) (*Checkout, error) {
	return nil, ErrUnsupported(b.DriverName, OpChargeSavedCard)
}

// Complete is unsupported.
func (b Base) Complete(context.Context, *DriverConfig, *PaymentRef) (*Inquiry, error) {
	return nil, ErrUnsupported(b.DriverName, OpComplete)
}

// ProviderMethods is empty.
func (b Base) ProviderMethods(context.Context, *DriverConfig, Money) ([]ProviderMethod, error) {
	return []ProviderMethod{}, nil
}

// ClaimsWebhook claims every request.
func (b Base) ClaimsWebhook(*IncomingRequest) bool { return true }

// WebhookTolerance is 0.
func (b Base) WebhookTolerance() uint64 { return 0 }

// WebhookAck is the default acknowledgement.
func (b Base) WebhookAck() WebhookAck { return DefaultWebhookAck() }

// VerifyReturn extracts the reference without verifying.
func (b Base) VerifyReturn(_ context.Context, _ *DriverConfig, request *IncomingRequest) (*ReturnOutcome, error) {
	return DefaultReturn(request), nil
}

// DefaultReturn reads reference, merchantOrderId, merchantRefNumber or merchant_order_id.
func DefaultReturn(request *IncomingRequest) *ReturnOutcome {
	fields := request.Fields()
	out := &ReturnOutcome{}
	for _, key := range []string{"reference", "merchantOrderId", "merchantRefNumber", "merchant_order_id"} {
		if v, ok := fields[key]; ok {
			if v != "" {
				out.Reference = &v
			}
			break
		}
	}
	return out
}

// SortedKeys returns a map's keys in order.
func SortedKeys[V any](m map[string]V) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}
