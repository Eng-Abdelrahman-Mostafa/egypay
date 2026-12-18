// Package stripe is the Stripe driver: hosted Checkout Sessions, PaymentIntent inquiry, refunds,
// manual capture and cancellation, saved cards charged off-session, and `Stripe-Signature`
// webhooks (disputes included).
//
// Credentials: `secret_key` (`sk_test_…`/`rk_test_…` in sandbox mode, `sk_live_…`/`rk_live_…`
// in live mode: a key that contradicts the mode is refused) and `webhook_secret` (the endpoint's
// `whsec_…`; several, comma-separated, while rolling it). Options: `base_url`, `api_version` (the
// `Stripe-Version` header, default APIVersion), `ui_mode` (`hosted_page`, the default, or
// `embedded_page`), `capture` (`manual` holds the money for a later capture), `adaptive_pricing`
// (`false` turns Stripe's own currency localisation off for the session), `account_country`
// (`AE` allows the three-decimal currencies), `webhook_tolerance` (seconds, default
// DefaultTolerance, checked in both directions).
//
// Webhook endpoints must send snapshot events (the full object), with an API version of the same
// release train as APIVersion: the signature then covers the amount, and a verified
// `checkout.session.*` or `payment_intent.*` event settles the payment directly. Thin events are
// refused as a configuration error.
package stripe

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"slices"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

// SignatureHeader is the webhook signature header.
const SignatureHeader = "stripe-signature"

// APIVersion is the API version egypay is written against (sent as `Stripe-Version`).
const APIVersion = "2026-12-16.endive"

// DefaultTolerance is the replay window, in seconds (Stripe's libraries use 300).
const DefaultTolerance uint64 = 300

// ReturnSessionParam is the query parameter egypay adds to the success URL; Stripe replaces the
// literal `{CHECKOUT_SESSION_ID}` with the session id.
const ReturnSessionParam = "session_id"

const host = "https://api.stripe.com"

// Currencies Stripe charges without decimals (its wire amount is whole units).
var zeroDecimal = []string{"BIF", "CLP", "DJF", "GNF", "JPY", "KMF", "KRW", "MGA", "PYG", "RWF",
	"VND", "VUV", "XAF", "XOF", "XPF"}

// Sent as two-decimal amounts whose decimals must be `00`.
var twoDecimalWhole = []string{"ISK", "UGX"}

// Three-decimal currencies (UAE accounts only).
var threeDecimal = []string{"BHD", "JOD", "KWD", "OMR", "TND"}

func base(config *gateway.DriverConfig) string { return config.BaseURL(host, host) }

// secretKey refuses a key whose prefix contradicts the configured mode, so a sandbox config can
// never charge live (and the reverse).
func secretKey(config *gateway.DriverConfig) (string, error) {
	key, err := config.Secret("secret_key")
	if err != nil {
		return "", err
	}
	live := strings.HasPrefix(key, "sk_live_") || strings.HasPrefix(key, "rk_live_")
	test := strings.HasPrefix(key, "sk_test_") || strings.HasPrefix(key, "rk_test_")
	expectedLive := config.Mode == gateway.Live
	if (expectedLive && test) || (!expectedLive && live) {
		kind := "test"
		if expectedLive {
			kind = "live"
		}
		return "", gateway.ErrNotConfigured(config.Name,
			fmt.Sprintf("a %s secret_key (the key's prefix contradicts the mode)", kind))
	}
	return key, nil
}

func headers(config *gateway.DriverConfig) ([]gateway.Header, error) {
	key, err := secretKey(config)
	if err != nil {
		return nil, err
	}
	return []gateway.Header{
		{Name: "Authorization", Value: "Bearer " + key},
		{Name: "Stripe-Version", Value: config.GetOr("api_version", APIVersion)},
	}, nil
}

func withKey(config *gateway.DriverConfig, key string) ([]gateway.Header, error) {
	h, err := headers(config)
	if err != nil {
		return nil, err
	}
	return append(h, gateway.Header{Name: "Idempotency-Key", Value: key}), nil
}

// WireExponent is the exponent Stripe's wire amounts use for currency.
func WireExponent(currency string) int {
	code := strings.ToUpper(currency)
	switch {
	case slices.Contains(zeroDecimal, code):
		return 0
	case slices.Contains(threeDecimal, code):
		return 3
	}
	return 2
}

func pow10(n int) int64 {
	out := int64(1)
	for i := 0; i < n; i++ {
		out *= 10
	}
	return out
}

// ToWire is an egypay amount as Stripe's wire integer; invalid_request when the amount can't be
// expressed (an ISK/UGX amount in fractions).
func ToWire(money gateway.Money) (int64, error) {
	code := money.Currency.Code()
	iso := money.Currency.Exponent()
	wire := WireExponent(code)
	var minor int64
	if wire >= iso {
		factor := pow10(wire - iso)
		if money.Minor != 0 && (money.Minor > math.MaxInt64/factor || money.Minor < math.MinInt64/factor) {
			return 0, gateway.ErrInvalidRequest("amount too large")
		}
		minor = money.Minor * factor
	} else {
		factor := pow10(iso - wire)
		if money.Minor%factor != 0 {
			return 0, gateway.ErrInvalidRequest("Stripe takes %s in whole units", code)
		}
		minor = money.Minor / factor
	}
	if slices.Contains(twoDecimalWhole, code) && minor%100 != 0 {
		return 0, gateway.ErrInvalidRequest("Stripe takes %s in whole units", code)
	}
	return minor, nil
}

// FromWire is a Stripe wire integer as an egypay amount.
func FromWire(amount int64, currency gateway.Currency) gateway.Money {
	iso := currency.Exponent()
	wire := WireExponent(currency.Code())
	var minor int64
	if wire >= iso {
		minor = amount / pow10(wire-iso)
	} else {
		factor := pow10(iso - wire)
		switch {
		case amount > 0 && amount > math.MaxInt64/factor:
			minor = math.MaxInt64
		case amount < 0 && amount < math.MinInt64/factor:
			minor = math.MinInt64
		default:
			minor = amount * factor
		}
	}
	return gateway.NewMoney(minor, currency)
}

func text(value any, ptr string) *string {
	if t, ok := gateway.Text(value, ptr); ok {
		return &t
	}
	return nil
}

func textOr(value any, ptr string) string {
	t, _ := gateway.Text(value, ptr)
	return t
}

func firstText(value any, ptrs ...string) *string {
	if t, ok := gateway.FirstText(value, ptrs...); ok {
		return &t
	}
	return nil
}

// integer is the value at ptr when it is a JSON integer (i64).
func integer(value any, ptr string) (int64, bool) {
	v, ok := gateway.Pointer(value, ptr)
	if !ok {
		return 0, false
	}
	n, isNumber := v.(json.Number)
	if !isNumber {
		return 0, false
	}
	i, err := strconv.ParseInt(n.String(), 10, 64)
	return i, err == nil
}

// unsigned is the value at ptr when it is a non-negative JSON integer (u64).
func unsigned(value any, ptr string) (uint64, bool) {
	v, ok := gateway.Pointer(value, ptr)
	if !ok {
		return 0, false
	}
	n, isNumber := v.(json.Number)
	if !isNumber {
		return 0, false
	}
	u, err := strconv.ParseUint(n.String(), 10, 64)
	return u, err == nil
}

func isObject(value any) bool {
	_, ok := value.(map[string]any)
	return ok
}

func field(value any, key string) (any, bool) {
	m, ok := value.(map[string]any)
	if !ok {
		return nil, false
	}
	v, ok := m[key]
	return v, ok
}

func currencyOf(value any, fallback gateway.Currency) gateway.Currency {
	if code, ok := gateway.Text(value, "/currency"); ok {
		if c, err := gateway.ParseCurrency(strings.ToUpper(code)); err == nil {
			return c
		}
	}
	return fallback
}

func moneyAt(value any, ptr string, fallback gateway.Currency) *gateway.Money {
	amount, ok := integer(value, ptr)
	if !ok {
		return nil
	}
	m := FromWire(amount, currencyOf(value, fallback))
	return &m
}

// SignedPayload is the string a webhook is signed over: `"{t}.{raw body}"`.
func SignedPayload(timestamp string, body []byte) []byte {
	payload := make([]byte, 0, len(timestamp)+1+len(body))
	payload = append(payload, timestamp...)
	payload = append(payload, '.')
	return append(payload, body...)
}

// SignatureHeaderValue is a `Stripe-Signature` header for body signed at timestamp with secret.
func SignatureHeaderValue(secret string, timestamp int64, body []byte) string {
	t := strconv.FormatInt(timestamp, 10)
	return fmt.Sprintf("t=%s,v1=%s", t, signature.HMACSHA256Hex([]byte(secret), SignedPayload(t, body)))
}

// ParseSignatureHeader is the timestamp and the `v1` signatures of a `Stripe-Signature` header
// (`v0` and other entries are ignored). ok is false without a numeric `t`; the list is empty
// without any `v1`.
func ParseSignatureHeader(header string) (timestamp string, signatures []string, ok bool) {
	for _, part := range strings.Split(header, ",") {
		key, value, found := strings.Cut(strings.TrimSpace(part), "=")
		if !found {
			continue
		}
		switch {
		case key == "t" && value != "" && allDigits(value):
			timestamp, ok = value, true
		case key == "v1" && value != "":
			signatures = append(signatures, strings.ToLower(value))
		}
	}
	return timestamp, signatures, ok
}

func allDigits(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

// VerifySignature verifies a `Stripe-Signature` header (nil: absent) over body with any of
// secrets at now (Unix seconds), rejecting timestamps more than tolerance seconds away in either
// direction (0: no check). It returns the signed timestamp; missing_signature (no header, or no
// `v1`), invalid_signature, stale_callback.
func VerifySignature(driver string, header *string, body []byte, secrets []string, now int64, tolerance uint64) (int64, error) {
	if header == nil || strings.TrimSpace(*header) == "" {
		return 0, gateway.ErrMissingSignature(driver)
	}
	timestamp, signatures, ok := ParseSignatureHeader(*header)
	if !ok {
		return 0, gateway.ErrInvalidSignature(driver)
	}
	if len(signatures) == 0 {
		return 0, gateway.ErrMissingSignature(driver)
	}
	payload := SignedPayload(timestamp, body)
	matched := false
	for _, secret := range secrets {
		if secret == "" {
			continue
		}
		expected := signature.HMACSHA256Hex([]byte(secret), payload)
		for _, candidate := range signatures {
			if signature.HexEq(expected, candidate) {
				matched = true
			}
		}
	}
	if !matched {
		return 0, gateway.ErrInvalidSignature(driver)
	}
	signedAt, err := strconv.ParseInt(timestamp, 10, 64)
	if err != nil {
		return 0, gateway.ErrInvalidSignature(driver)
	}
	if tolerance > 0 && absDiff(now, signedAt) > tolerance {
		return 0, gateway.ErrStaleCallback(driver)
	}
	return signedAt, nil
}

func absDiff(a, b int64) uint64 {
	if a >= b {
		return uint64(a) - uint64(b)
	}
	return uint64(b) - uint64(a)
}

func tolerance(config *gateway.DriverConfig) uint64 {
	if v, ok := config.Get("webhook_tolerance"); ok {
		if n, err := strconv.ParseUint(strings.TrimSpace(v), 10, 64); err == nil {
			return n
		}
	}
	return DefaultTolerance
}

// MethodType is the Stripe `payment_method_types` value of a method; invalid_request for a
// method Stripe Checkout doesn't name.
func MethodType(method gateway.Method) (string, error) {
	switch method.Type {
	case gateway.MethodCard, gateway.MethodApplePay, gateway.MethodGooglePay:
		return "card", nil
	case gateway.MethodLink:
		return "link", nil
	case gateway.MethodPayPal:
		return "paypal", nil
	case gateway.MethodOther:
		return method.Value, nil
	}
	return "", gateway.ErrInvalidRequest("Stripe Checkout doesn't offer %s", method)
}

func methodOf(kind string, wallet *string) gateway.Method {
	switch kind {
	case "card":
		if wallet != nil {
			switch *wallet {
			case "apple_pay":
				return gateway.Simple(gateway.MethodApplePay)
			case "google_pay":
				return gateway.Simple(gateway.MethodGooglePay)
			}
		}
		return gateway.Card
	case "link":
		return gateway.Simple(gateway.MethodLink)
	case "paypal":
		return gateway.Simple(gateway.MethodPayPal)
	}
	return gateway.OtherMethod(kind)
}

func chargeMethod(charge any) *gateway.Method {
	kind, ok := gateway.Text(charge, "/payment_method_details/type")
	if !ok {
		return nil
	}
	m := methodOf(kind, text(charge, "/payment_method_details/card/wallet/type"))
	return &m
}

// IntentStatus is the status of a PaymentIntent. session says whether it belongs to a Checkout
// Session (the customer may retry a failed attempt on the page, so it stays pending).
func IntentStatus(status string, session bool) gateway.Status {
	switch status {
	case "succeeded":
		return gateway.StatusPaid
	case "requires_capture":
		return gateway.StatusAuthorized
	case "canceled":
		return gateway.StatusCancelled
	case "requires_action":
		return gateway.StatusRequiresAction
	case "requires_payment_method":
		if !session {
			return gateway.StatusFailed
		}
	}
	return gateway.StatusPending
}

// SessionStatus is the status of a Checkout Session (with its expanded PaymentIntent, when there
// is one).
func SessionStatus(session any) gateway.Status {
	status := textOr(session, "/status")
	paid := textOr(session, "/payment_status")
	var result gateway.Status
	switch {
	case paid == "paid":
		result = gateway.StatusPaid
	case status == "expired":
		result = gateway.StatusExpired
	default:
		result = gateway.StatusPending
	}
	if intent, ok := field(session, "payment_intent"); ok && isObject(intent) {
		switch textOr(intent, "/status") {
		case "requires_capture":
			if result != gateway.StatusPaid {
				result = gateway.StatusAuthorized
			}
		case "canceled":
			if result != gateway.StatusPaid {
				result = gateway.StatusCancelled
			}
		case "succeeded":
			result = gateway.StatusPaid
		}
	}
	return result
}

// refundedStatus is a paid charge's refund progress.
func refundedStatus(charge any, status gateway.Status) gateway.Status {
	if status != gateway.StatusPaid {
		return status
	}
	amount, _ := integer(charge, "/amount")
	refunded, _ := integer(charge, "/amount_refunded")
	switch {
	case refunded == 0:
		return status
	case amount > 0 && refunded >= amount:
		return gateway.StatusRefunded
	}
	return gateway.StatusPartiallyRefunded
}

// savedCard is the saved card a PaymentIntent set up for later off-session charges.
func savedCard(intent any) *gateway.CardToken {
	if textOr(intent, "/setup_future_usage") != "off_session" {
		return nil
	}
	customer := firstText(intent, "/customer/id", "/customer")
	if customer == nil {
		return nil
	}
	method, ok := field(intent, "payment_method")
	if !ok {
		return nil
	}
	var id string
	if isObject(method) {
		t, ok := gateway.Text(method, "/id")
		if !ok {
			return nil
		}
		id = t
	} else {
		s, ok := method.(string)
		if !ok {
			return nil
		}
		id = s
	}
	card := gateway.NewCardToken(id)
	card.ProviderCustomer = customer
	if details, ok := field(method, "card"); ok {
		card.LastFour = text(details, "/last4")
		card.Brand = text(details, "/brand")
		if m, ok := unsigned(details, "/exp_month"); ok && m <= math.MaxUint8 {
			card.ExpiryMonth = gateway.Ptr(int(m))
		}
		if y, ok := unsigned(details, "/exp_year"); ok && y <= math.MaxUint16 {
			card.ExpiryYear = gateway.Ptr(int(y))
		}
	}
	return card
}

func errorFields(body any) (string, string) {
	code, _ := gateway.FirstText(body, "/error/decline_code", "/error/code", "/error/type")
	message, _ := gateway.Text(body, "/error/message")
	return code, message
}

func returnURLWithSession(url string) string {
	separator := "?"
	if strings.Contains(url, "?") {
		separator = "&"
	}
	return url + separator + ReturnSessionParam + "={CHECKOUT_SESSION_ID}"
}

func cancelURL(url string) string {
	separator := "?"
	if strings.Contains(url, "?") {
		separator = "&"
	}
	return url + separator + "cancelled=1"
}

// readIntent fills inquiry fields from a PaymentIntent (expanded `latest_charge` and
// `payment_method`).
func readIntent(inquiry *gateway.Inquiry, intent any, fallback gateway.Currency) {
	inquiry.TransactionID = text(intent, "/id")
	charge, hasCharge := field(intent, "latest_charge")
	hasCharge = hasCharge && isObject(charge)
	if inquiry.Status == gateway.StatusPaid {
		inquiry.Amount = moneyAt(intent, "/amount_received", fallback)
		if hasCharge {
			inquiry.Status = refundedStatus(charge, inquiry.Status)
			if refunded := moneyAt(charge, "/amount_refunded", fallback); refunded != nil && refunded.Minor > 0 {
				inquiry.Refunded = refunded
			} else {
				inquiry.Refunded = nil
			}
		}
	}
	if hasCharge {
		inquiry.Method = chargeMethod(charge)
		inquiry.PayerCountry = text(charge, "/payment_method_details/card/country")
		if balance, ok := field(charge, "balance_transaction"); ok && isObject(balance) {
			net, okNet := integer(balance, "/net")
			code, okCode := gateway.Text(balance, "/currency")
			if okNet && okCode {
				if currency, err := gateway.ParseCurrency(strings.ToUpper(code)); err == nil {
					m := FromWire(net, currency)
					inquiry.Settled = &m
				}
			}
		}
	}
	if details, ok := field(intent, "presentment_details"); ok {
		amount, okAmount := integer(details, "/presentment_amount")
		code, okCode := gateway.Text(details, "/presentment_currency")
		if okAmount && okCode {
			if currency, err := gateway.ParseCurrency(strings.ToUpper(code)); err == nil {
				m := FromWire(amount, currency)
				inquiry.CustomerPaid = &m
			}
		}
	}
	inquiry.Card = savedCard(intent)
}

func operationStatus(status string) gateway.OperationStatus {
	switch status {
	case "succeeded", "canceled":
		return gateway.OperationSucceeded
	case "failed":
		return gateway.OperationFailed
	}
	return gateway.OperationPending
}

// formJSON is the form as a JSON object (the request recorded on the checkout).
func formJSON(form []gateway.QueryPair) map[string]any {
	out := make(map[string]any, len(form))
	for _, p := range form {
		out[p.Name] = p.Value
	}
	return out
}

func truncate(s string, n int) string {
	r := []rune(s)
	if len(r) > n {
		r = r[:n]
	}
	return string(r)
}

// Gateway is the Stripe driver.
type Gateway struct{ gateway.Base }

// New is the `stripe` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "stripe"}} }

func (*Gateway) sessionIntent(ctx context.Context, config *gateway.DriverConfig, session string) (*string, error) {
	http := gateway.NewHTTP(config)
	h, err := headers(config)
	if err != nil {
		return nil, err
	}
	response, err := http.Get(ctx, base(config)+"/v1/checkout/sessions/"+session, h, nil)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return firstText(response.Body, "/payment_intent/id", "/payment_intent"), nil
}

func (g *Gateway) intentID(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (string, error) {
	if payment.TransactionID != nil && *payment.TransactionID != "" {
		return *payment.TransactionID, nil
	}
	reference, err := payment.RequireProviderReference(config.Name)
	if err != nil {
		return "", err
	}
	if strings.HasPrefix(reference, "pi_") {
		return reference, nil
	}
	id, err := g.sessionIntent(ctx, config, reference)
	if err != nil {
		return "", err
	}
	if id == nil {
		return "", gateway.ErrInvalidState(payment.Reference, "without a PaymentIntent yet", "refunded or captured")
	}
	return *id, nil
}

func (*Gateway) post(ctx context.Context, config *gateway.DriverConfig, path string, form []gateway.QueryPair, key string) (any, error) {
	http := gateway.NewHTTP(config)
	h, err := withKey(config, key)
	if err != nil {
		return nil, err
	}
	response, err := http.PostForm(ctx, base(config)+path, h, form)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return response.Body, nil
}

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets: []string{"secret_key", "webhook_secret"},
		Options: []string{"base_url", "api_version", "ui_mode", "capture", "adaptive_pricing",
			"account_country", "publishable_key", "webhook_tolerance"},
		Required: []string{"secret_key", "webhook_secret"},
	}
}

// Capabilities are what the driver does. Stripe presents most ISO currencies (EGP and SAR
// everywhere); the minimums are the documented ones. Three-decimal amounts are kept to multiples
// of 10, the safe choice until Stripe documents the rule.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpVoid, gateway.OpCapture, gateway.OpCancel, gateway.OpWebhook, gateway.OpReturn,
			gateway.OpChargeSavedCard},
		Methods:                []string{"card", "apple_pay", "google_pay", "link"},
		SignatureCoversOutcome: true,
		SignedTimestamp:        true,
		PartialRefunds:         true,
		Currencies: gateway.CurrencyFacts{}.
			Minimum("USD", 50).
			Minimum("EUR", 50).
			Minimum("GBP", 30).
			Minimum("AED", 200).
			Step("BHD", 10).
			Step("JOD", 10).
			Step("KWD", 10).
			Step("OMR", 10).
			Step("TND", 10),
	}
}

type line struct {
	name     string
	price    gateway.Money
	quantity uint32
}

// Checkout creates a Checkout Session.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	code := request.Amount.Currency.Code()
	if slices.Contains(threeDecimal, code) {
		if country, ok := config.Get("account_country"); !ok || !strings.EqualFold(country, "AE") {
			return nil, gateway.ErrInvalidRequest("Stripe takes %s only on UAE accounts (account_country=AE)", code)
		}
	}
	currency := strings.ToLower(code)
	locale := "en"
	if request.Language == gateway.Arabic {
		locale = "ar"
	}
	form := []gateway.QueryPair{
		{Name: "mode", Value: "payment"},
		{Name: "client_reference_id", Value: request.Reference},
		{Name: "metadata[egypay_reference]", Value: request.Reference},
		{Name: "payment_intent_data[metadata][egypay_reference]", Value: request.Reference},
		{Name: "locale", Value: locale},
	}
	// The lines must add up to the attempt's amount (a surcharge or a conversion breaks the
	// items' sum): one line for the whole amount then.
	items := request.ItemsOrTotal()
	var sum int64
	sameCurrency := true
	for _, item := range items {
		sum += item.UnitPrice.Minor * int64(item.Quantity)
		sameCurrency = sameCurrency && item.UnitPrice.Currency == request.Amount.Currency
	}
	var lines []line
	if sum == request.Amount.Minor && sameCurrency {
		for _, item := range items {
			lines = append(lines, line{item.Name, item.UnitPrice, item.Quantity})
		}
	} else {
		lines = []line{{request.DescriptionOr("Order " + request.Reference), request.Amount, 1}}
	}
	for i, l := range lines {
		prefix := fmt.Sprintf("line_items[%d]", i)
		wire, err := ToWire(l.price)
		if err != nil {
			return nil, err
		}
		name := truncate(l.name, 250)
		if strings.TrimSpace(name) == "" {
			name = request.Reference
		}
		form = append(form,
			gateway.QueryPair{Name: prefix + "[quantity]", Value: strconv.FormatUint(uint64(l.quantity), 10)},
			gateway.QueryPair{Name: prefix + "[price_data][currency]", Value: currency},
			gateway.QueryPair{Name: prefix + "[price_data][unit_amount]", Value: strconv.FormatInt(wire, 10)},
			gateway.QueryPair{Name: prefix + "[price_data][product_data][name]", Value: name},
		)
	}
	for _, key := range gateway.SortedKeys(request.Metadata) {
		value, ok := request.Metadata[key].(string)
		if ok && len(key) <= 40 && !strings.HasPrefix(key, "egypay_") {
			form = append(form, gateway.QueryPair{Name: "metadata[" + key + "]", Value: truncate(value, 500)})
		}
	}
	mode, _ := config.Get("ui_mode")
	embedded := mode == "embedded_page" || mode == "embedded"
	if embedded {
		form = append(form, gateway.QueryPair{Name: "ui_mode", Value: "embedded_page"})
		if request.ReturnURL == nil {
			return nil, gateway.ErrInvalidRequest("an embedded Stripe Checkout needs a return URL")
		}
		form = append(form, gateway.QueryPair{Name: "return_url", Value: returnURLWithSession(*request.ReturnURL)})
	} else if request.ReturnURL != nil {
		form = append(form,
			gateway.QueryPair{Name: "success_url", Value: returnURLWithSession(*request.ReturnURL)},
			gateway.QueryPair{Name: "cancel_url", Value: cancelURL(*request.ReturnURL)},
		)
	}
	seconds := uint64(24 * 3600)
	if request.ExpiresIn != nil {
		seconds = *request.ExpiresIn
	}
	seconds = min(max(seconds, 1800), 24*3600)
	expires := gateway.Now(ctx).Unix() + int64(seconds)
	form = append(form, gateway.QueryPair{Name: "expires_at", Value: strconv.FormatInt(expires, 10)})
	providerCustomer, hasCustomer := request.Options["provider_customer"].(string)
	save := request.OptionBool("save_card")
	if hasCustomer {
		form = append(form, gateway.QueryPair{Name: "customer", Value: providerCustomer})
	} else {
		if request.Customer.Email != "" {
			form = append(form, gateway.QueryPair{Name: "customer_email", Value: request.Customer.Email})
		}
		if save {
			form = append(form, gateway.QueryPair{Name: "customer_creation", Value: "always"})
		}
	}
	if save {
		form = append(form, gateway.QueryPair{Name: "payment_intent_data[setup_future_usage]", Value: "off_session"})
	}
	if c, ok := config.Get("capture"); ok && c == "manual" {
		form = append(form, gateway.QueryPair{Name: "payment_intent_data[capture_method]", Value: "manual"})
	}
	if v, ok := config.Get("adaptive_pricing"); ok && (v == "false" || v == "0" || v == "off") {
		form = append(form, gateway.QueryPair{Name: "adaptive_pricing[enabled]", Value: "false"})
	}
	var types []string
	for _, method := range request.Methods {
		kind, err := MethodType(method)
		if err != nil {
			return nil, err
		}
		if !slices.Contains(types, kind) {
			types = append(types, kind)
		}
	}
	for i, kind := range types {
		form = append(form, gateway.QueryPair{Name: fmt.Sprintf("payment_method_types[%d]", i), Value: kind})
	}
	http := gateway.NewHTTP(config)
	h, err := withKey(config, "egypay:"+request.Reference+":checkout")
	if err != nil {
		return nil, err
	}
	response, err := http.PostForm(ctx, base(config)+"/v1/checkout/sessions", h, form)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	session, ok := gateway.Text(response.Body, "/id")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the session has no id")
	}
	var action gateway.Action
	if embedded {
		var publicKey *string
		if key, ok := config.Get("publishable_key"); ok {
			publicKey = &key
		}
		action = gateway.HostedSession(textOr(response.Body, "/client_secret"), "",
			gateway.Ptr("https://js.stripe.com/v3/"), publicKey)
	} else {
		url, ok := gateway.Text(response.Body, "/url")
		if !ok {
			return nil, gateway.ErrDecode(config.Name, "the session has no url")
		}
		action = gateway.Redirect(url)
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &session,
		Status:            gateway.StatusPending,
		Action:            action,
		Amount:            request.Amount,
		RawRequest:        http.Redact(formJSON(form)),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire reads a PaymentIntent (`pi_…`) or a Checkout Session with its PaymentIntent expanded.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	id, err := payment.RequireProviderReference(config.Name)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	fallback := payment.Amount.Currency
	h, err := headers(config)
	if err != nil {
		return nil, err
	}
	if strings.HasPrefix(id, "pi_") {
		response, err := http.Get(ctx, base(config)+"/v1/payment_intents/"+id, h, []gateway.QueryPair{
			{Name: "expand[]", Value: "latest_charge.balance_transaction"},
			{Name: "expand[]", Value: "payment_method"},
		})
		if err != nil {
			return nil, err
		}
		if response, err = http.Ensure(response, errorFields); err != nil {
			return nil, err
		}
		intent := response.Body
		raw := textOr(intent, "/status")
		inquiry := gateway.NewInquiry(IntentStatus(raw, false), raw)
		inquiry.Reference = text(intent, "/metadata/egypay_reference")
		inquiry.ProviderReference = &id
		readIntent(inquiry, intent, fallback)
		inquiry.Raw = http.Redact(intent)
		return inquiry, nil
	}
	response, err := http.Get(ctx, base(config)+"/v1/checkout/sessions/"+id, h, []gateway.QueryPair{
		{Name: "expand[]", Value: "payment_intent"},
		{Name: "expand[]", Value: "payment_intent.latest_charge.balance_transaction"},
		{Name: "expand[]", Value: "payment_intent.payment_method"},
	})
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	session := response.Body
	raw := textOr(session, "/status") + ":" + textOr(session, "/payment_status")
	inquiry := gateway.NewInquiry(SessionStatus(session), raw)
	inquiry.Reference = firstText(session, "/metadata/egypay_reference", "/client_reference_id")
	inquiry.ProviderReference = &id
	if intent, ok := field(session, "payment_intent"); ok && isObject(intent) {
		readIntent(inquiry, intent, fallback)
	} else if inquiry.Status == gateway.StatusPaid {
		inquiry.Amount = moneyAt(session, "/amount_total", fallback)
	}
	inquiry.Raw = http.Redact(session)
	return inquiry, nil
}

// Refund refunds part or all of the payment's PaymentIntent.
func (g *Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	intent, err := g.intentID(ctx, config, payment)
	if err != nil {
		return nil, err
	}
	wire, err := ToWire(request.Amount)
	if err != nil {
		return nil, err
	}
	form := []gateway.QueryPair{
		{Name: "payment_intent", Value: intent},
		{Name: "amount", Value: strconv.FormatInt(wire, 10)},
		{Name: "metadata[egypay_reference]", Value: payment.Reference},
		{Name: "metadata[egypay_refund]", Value: request.RefundReference},
	}
	if request.Reason != nil {
		switch *request.Reason {
		case "duplicate", "fraudulent", "requested_by_customer":
			form = append(form, gateway.QueryPair{Name: "reason", Value: *request.Reason})
		}
	}
	body, err := g.post(ctx, config, "/v1/refunds", form, "egypay:"+request.RefundReference+":refund")
	if err != nil {
		return nil, err
	}
	status := gateway.OperationPending
	switch textOr(body, "/status") {
	case "succeeded":
		status = gateway.OperationSucceeded
	case "failed", "canceled":
		status = gateway.OperationFailed
	}
	return &gateway.OperationResult{Status: status, ProviderID: text(body, "/id"), Amount: request.Amount,
		Raw: gateway.NewHTTP(config).Redact(body)}, nil
}

// Void cancels the payment's PaymentIntent.
func (g *Gateway) Void(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	intent, err := g.intentID(ctx, config, payment)
	if err != nil {
		return nil, err
	}
	body, err := g.post(ctx, config, "/v1/payment_intents/"+intent+"/cancel", nil, "egypay:"+payment.Reference+":cancel")
	if err != nil {
		return nil, err
	}
	return &gateway.OperationResult{Status: operationStatus(textOr(body, "/status")), ProviderID: text(body, "/id"),
		Amount: payment.Amount, Raw: gateway.NewHTTP(config).Redact(body)}, nil
}

// Capture captures an authorised PaymentIntent.
func (g *Gateway) Capture(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, amount gateway.Money) (*gateway.OperationResult, error) {
	intent, err := g.intentID(ctx, config, payment)
	if err != nil {
		return nil, err
	}
	wire, err := ToWire(amount)
	if err != nil {
		return nil, err
	}
	w := strconv.FormatInt(wire, 10)
	body, err := g.post(ctx, config, "/v1/payment_intents/"+intent+"/capture",
		[]gateway.QueryPair{{Name: "amount_to_capture", Value: w}},
		"egypay:"+payment.Reference+":capture:"+w)
	if err != nil {
		return nil, err
	}
	return &gateway.OperationResult{Status: operationStatus(textOr(body, "/status")), ProviderID: text(body, "/id"),
		Amount: amount, Raw: gateway.NewHTTP(config).Redact(body)}, nil
}

// Cancel expires an open Checkout Session (a PaymentIntent is voided).
func (g *Gateway) Cancel(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	id, err := payment.RequireProviderReference(config.Name)
	if err != nil {
		return nil, err
	}
	if strings.HasPrefix(id, "pi_") {
		return g.Void(ctx, config, payment)
	}
	body, err := g.post(ctx, config, "/v1/checkout/sessions/"+id+"/expire", nil, "egypay:"+payment.Reference+":cancel")
	if err != nil {
		return nil, err
	}
	status := gateway.OperationFailed
	if textOr(body, "/status") == "expired" {
		status = gateway.OperationSucceeded
	}
	return &gateway.OperationResult{Status: status, ProviderID: text(body, "/id"), Amount: payment.Amount,
		Raw: gateway.NewHTTP(config).Redact(body)}, nil
}

// ChargeSaved charges a saved card off-session with a confirmed PaymentIntent.
func (*Gateway) ChargeSaved(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest, card *gateway.CardToken) (*gateway.Checkout, error) {
	if card.ProviderCustomer == nil {
		return nil, gateway.ErrInvalidRequest("a saved Stripe card needs its customer")
	}
	wire, err := ToWire(request.Amount)
	if err != nil {
		return nil, err
	}
	form := []gateway.QueryPair{
		{Name: "amount", Value: strconv.FormatInt(wire, 10)},
		{Name: "currency", Value: strings.ToLower(request.Amount.Currency.Code())},
		{Name: "customer", Value: *card.ProviderCustomer},
		{Name: "payment_method", Value: card.Token},
		{Name: "off_session", Value: "true"},
		{Name: "confirm", Value: "true"},
		{Name: "metadata[egypay_reference]", Value: request.Reference},
		{Name: "metadata[egypay_flow]", Value: "off_session"},
	}
	http := gateway.NewHTTP(config)
	h, err := withKey(config, "egypay:"+request.Reference+":charge")
	if err != nil {
		return nil, err
	}
	response, err := http.PostForm(ctx, base(config)+"/v1/payment_intents", h, form)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	intent := response.Body
	id, ok := gateway.Text(intent, "/id")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the payment intent has no id")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &id,
		Status:            IntentStatus(textOr(intent, "/status"), false),
		Action:            gateway.AwaitApproval("card", nil),
		Amount:            request.Amount,
		RawRequest:        http.Redact(formJSON(form)),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// ParseWebhook verifies the `Stripe-Signature` header and normalises the event.
func (*Gateway) ParseWebhook(ctx context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	secret, err := config.Secret("webhook_secret")
	if err != nil {
		return nil, err
	}
	var secrets []string
	for _, s := range strings.Split(secret, ",") {
		secrets = append(secrets, strings.TrimSpace(s))
	}
	var header *string
	if v, ok := request.Header(SignatureHeader); ok {
		header = &v
	}
	signedAt, err := VerifySignature(config.Name, header, request.Body, secrets, gateway.Now(ctx).Unix(), tolerance(config))
	if err != nil {
		return nil, err
	}
	event, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	return parseEvent(config, event, signedAt)
}

// ClaimsWebhook reports a `Stripe-Signature` header.
func (*Gateway) ClaimsWebhook(request *gateway.IncomingRequest) bool {
	_, ok := request.Header(SignatureHeader)
	return ok
}

// WebhookTolerance is DefaultTolerance.
func (*Gateway) WebhookTolerance() uint64 { return DefaultTolerance }

// VerifyReturn reads the session id from the return; the return is unsigned: it only names the
// session to ask about.
func (*Gateway) VerifyReturn(_ context.Context, _ *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	fields := request.Fields()
	out := &gateway.ReturnOutcome{}
	if id, ok := fields[ReturnSessionParam]; ok && id != "" && !strings.Contains(id, "{") {
		out.ProviderReference = &id
	}
	return out, nil
}

// train is the release train of an API version (`2026-12-16.endive` → `endive`).
func train(version string) string {
	if i := strings.LastIndex(version, "."); i >= 0 {
		return version[i+1:]
	}
	return version
}

// parseEvent normalises a verified event.
func parseEvent(config *gateway.DriverConfig, event any, signedAt int64) (*gateway.WebhookEvent, error) {
	object, hasObject := gateway.Pointer(event, "/data/object")
	if textOr(event, "/object") == "v2.core.event" || !hasObject {
		return nil, gateway.ErrConfig("%s: a thin Stripe event; the webhook endpoint must send snapshot events", config.Name)
	}
	pinned := config.GetOr("api_version", APIVersion)
	if version, ok := gateway.Text(event, "/api_version"); ok && train(version) != train(pinned) {
		return nil, gateway.ErrInvalidRequest("%s: the webhook endpoint renders events with API version %s, not the %s release train egypay pins",
			config.Name, version, train(pinned))
	}
	id := textOr(event, "/id")
	kindName := textOr(event, "/type")
	fallback := gateway.USD
	kind := gateway.WebhookPayment
	var status gateway.Status
	switch {
	case kindName == "checkout.session.completed" || kindName == "checkout.session.async_payment_succeeded":
		status = SessionStatus(object)
	case kindName == "checkout.session.async_payment_failed":
		status = gateway.StatusFailed
	case kindName == "checkout.session.expired":
		status = gateway.StatusExpired
	case kindName == "payment_intent.succeeded" || kindName == "payment_intent.payment_failed" ||
		kindName == "payment_intent.canceled" || kindName == "payment_intent.requires_action" ||
		kindName == "payment_intent.amount_capturable_updated":
		// A failed attempt inside a Checkout Session can be retried on the page; only a token
		// charge (off-session) fails for good.
		offSession := textOr(object, "/metadata/egypay_flow") == "off_session"
		if kindName == "payment_intent.payment_failed" && offSession {
			status = gateway.StatusFailed
		} else {
			status = IntentStatus(textOr(object, "/status"), !offSession)
		}
	case kindName == "charge.refunded":
		kind = gateway.WebhookRefund
		status = refundedStatus(object, gateway.StatusPaid)
	case strings.HasPrefix(kindName, "refund."):
		kind = gateway.WebhookRefund
		status = gateway.StatusPaid
	case strings.HasPrefix(kindName, "charge.dispute."):
		kind = gateway.WebhookDispute
		status = gateway.StatusPaid
	default:
		status = gateway.StatusPending
	}
	parsed := gateway.NewWebhookEvent(config.Name, status, kindName, "stripe:"+id)
	if id == "" {
		parsed.EventKey = fmt.Sprintf("stripe:%s:%d", kindName, signedAt)
	}
	parsed.Kind = kind
	parsed.SignedAt = &signedAt
	switch textOr(object, "/object") {
	case "checkout.session":
		parsed.Reference = firstText(object, "/metadata/egypay_reference", "/client_reference_id")
		parsed.ProviderReference = text(object, "/id")
		parsed.TransactionID = firstText(object, "/payment_intent/id", "/payment_intent")
		if status == gateway.StatusPaid {
			parsed.Amount = moneyAt(object, "/amount_total", fallback)
		}
	case "payment_intent":
		parsed.Reference = text(object, "/metadata/egypay_reference")
		parsed.TransactionID = text(object, "/id")
		if status == gateway.StatusPaid {
			parsed.Amount = moneyAt(object, "/amount_received", fallback)
		} else if status == gateway.StatusAuthorized {
			parsed.Amount = moneyAt(object, "/amount_capturable", fallback)
		}
	case "charge":
		parsed.TransactionID = text(object, "/payment_intent")
		parsed.Reference = text(object, "/metadata/egypay_reference")
		if kind == gateway.WebhookRefund {
			parsed.Amount = moneyAt(object, "/amount_refunded", fallback)
		}
	case "refund":
		parsed.TransactionID = text(object, "/payment_intent")
		parsed.Reference = text(object, "/metadata/egypay_reference")
	case "dispute":
		parsed.TransactionID = text(object, "/payment_intent")
		parsed.Dispute = &gateway.Dispute{ID: textOr(object, "/id"), State: textOr(object, "/status"),
			Reason: text(object, "/reason")}
		parsed.Amount = moneyAt(object, "/amount", fallback)
	}
	parsed.Raw = gateway.RedactedValue(event, config.SecretValues())
	return parsed, nil
}
