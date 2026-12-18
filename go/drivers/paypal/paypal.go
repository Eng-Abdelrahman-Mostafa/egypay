// Package paypal is the PayPal driver: Orders v2 (the PayPal wallet button flow), the capture
// that completes an approved order, refunds, saved PayPal wallets (vault v3, opt-in) and webhooks
// verified locally against PayPal's signing certificate.
//
// Credentials: `client_id`, `client_secret`. Options: `webhook_id` (the id of the webhook PayPal
// shows for your endpoint: required, it is part of every signed message), `base_url`, `verify`
// (`local`, the default, or `postback` to ask PayPal's verify API), `cert_hosts` (comma-separated
// hosts the signing certificate may come from; default `api.paypal.com` live,
// `api.sandbox.paypal.com` sandbox), `webhook_tolerance` (seconds a delivery's transmission time
// may be off, default 4 days: PayPal redelivers for 3 days), `accept_simulator` (sandbox only:
// accept the Webhooks Simulator's `WEBHOOK_ID`), `brand_name`, `expires_in` (seconds before an
// unapproved order counts as expired, default 3 hours), `vault` (`true` saves the PayPal wallet
// when the checkout asks to save it; only for merchant countries PayPal vaults for).
//
// PayPal has no EGP: route PayPal with a presentment currency it takes (USD, EUR, GBP, …).
//
// An approved order isn't paid until the merchant captures it: egypay captures it once (the
// return, the `CHECKOUT.ORDER.APPROVED` webhook and reconciliation all lead to the same claimed
// completion), and never for an intent another attempt already paid.
package paypal

import (
	"context"
	"crypto"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"hash/crc32"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

const (
	live    = "https://api-m.paypal.com"
	sandbox = "https://api-m.sandbox.paypal.com"
)

// AuthAlgo is the signing algorithm PayPal names in `paypal-auth-algo`.
const AuthAlgo = "SHA256withRSA"

// SimulatorWebhookID is the webhook id the Webhooks Simulator signs with.
const SimulatorWebhookID = "WEBHOOK_ID"

// DefaultTolerance is the default transmission-time window, in seconds (4 days: deliveries are
// retried for 3).
const DefaultTolerance uint64 = 4 * 24 * 3600

// Headers are the headers a PayPal webhook carries.
var Headers = [5]string{
	"paypal-transmission-id",
	"paypal-transmission-time",
	"paypal-transmission-sig",
	"paypal-cert-url",
	"paypal-auth-algo",
}

// Currencies are the currencies PayPal takes (BRL, CNY and MYR only for in-country accounts).
var Currencies = []string{
	"AUD", "BRL", "CAD", "CNY", "CZK", "DKK", "EUR", "HKD", "HUF", "ILS", "JPY", "MYR", "MXN",
	"TWD", "NZD", "NOK", "PHP", "PLN", "GBP", "SGD", "SEK", "CHF", "THB", "USD",
}

// Currencies PayPal takes without decimals.
var zeroDigit = []string{"HUF", "JPY", "TWD"}

func base(config *gateway.DriverConfig) string { return config.BaseURL(sandbox, live) }

func pow10(n int) int64 {
	out := int64(1)
	for i := 0; i < n; i++ {
		out *= 10
	}
	return out
}

// AmountValue is a PayPal amount (`"20.73"`, `"500"` for zero-digit currencies) from egypay
// minor units; invalid_request for a currency PayPal doesn't take, or a fraction of a zero-digit
// one.
func AmountValue(money gateway.Money) (string, error) {
	code := money.Currency.Code()
	if !slices.Contains(Currencies, code) {
		return "", gateway.ErrInvalidRequest("PayPal doesn't take %s; route it with a currency PayPal takes (USD, EUR, …)", code)
	}
	if slices.Contains(zeroDigit, code) {
		factor := pow10(money.Currency.Exponent())
		if money.Minor%factor != 0 {
			return "", gateway.ErrInvalidRequest("PayPal takes %s in whole units", code)
		}
		return strconv.FormatInt(money.Minor/factor, 10), nil
	}
	return money.Decimal(), nil
}

// MoneyOf is an egypay amount from PayPal's `{currency_code, value}`.
func MoneyOf(value any) *gateway.Money {
	code, ok := gateway.Text(value, "/currency_code")
	if !ok {
		return nil
	}
	currency, err := gateway.ParseCurrency(code)
	if err != nil {
		return nil
	}
	amount, ok := gateway.Text(value, "/value")
	if !ok {
		return nil
	}
	m, err := gateway.MoneyFromDecimal(amount, currency)
	if err != nil {
		return nil
	}
	return &m
}

func moneyAt(value any, ptr string) *gateway.Money {
	v, ok := gateway.Pointer(value, ptr)
	if !ok {
		return nil
	}
	return MoneyOf(v)
}

// CRC32 is the CRC-32 (IEEE) of the raw body, as PayPal's signed message writes it.
func CRC32(body []byte) uint32 { return crc32.ChecksumIEEE(body) }

// SignedMessage is the message PayPal signs:
// `{transmission_id}|{transmission_time}|{webhook_id}|{crc32}`.
func SignedMessage(transmissionID, transmissionTime, webhookID string, body []byte) string {
	return fmt.Sprintf("%s|%s|%s|%d", transmissionID, transmissionTime, webhookID, CRC32(body))
}

// TrustedCertURL is the certificate URL, rebuilt from its host and path, when it is on an allowed
// host and on PayPal's certificate path (`https:` only, no port, no query). ok is false
// otherwise: nothing is fetched.
func TrustedCertURL(raw string, hosts []string) (string, bool) {
	// A query or a fragment, even empty, is refused.
	if strings.ContainsAny(raw, "?#") {
		return "", false
	}
	parsed, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || parsed.Scheme != "https" || parsed.Opaque != "" || parsed.User != nil {
		return "", false
	}
	// The default port is no port (a URL parser drops it).
	if port := parsed.Port(); port != "" && port != "443" {
		return "", false
	}
	host := strings.ToLower(parsed.Hostname())
	if host == "" {
		return "", false
	}
	allowed := false
	for _, h := range hosts {
		if strings.EqualFold(h, host) {
			allowed = true
		}
	}
	if !allowed {
		return "", false
	}
	path := parsed.EscapedPath()
	name, ok := strings.CutPrefix(path, "/v1/notifications/certs/CERT-")
	if !ok || name == "" {
		return "", false
	}
	for _, c := range name {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-') {
			return "", false
		}
	}
	return "https://" + host + path, true
}

func certHosts(config *gateway.DriverConfig) []string {
	if list, ok := config.Get("cert_hosts"); ok && strings.TrimSpace(list) != "" {
		var out []string
		for _, h := range strings.Split(list, ",") {
			if h = strings.ToLower(strings.TrimSpace(h)); h != "" {
				out = append(out, h)
			}
		}
		return out
	}
	if config.Mode == gateway.Live {
		return []string{"api.paypal.com"}
	}
	return []string{"api.sandbox.paypal.com"}
}

// publicKey is the RSA public key of a PEM or DER certificate.
func publicKey(certificate []byte) (*rsa.PublicKey, bool) {
	der := certificate
	if strings.HasPrefix(string(certificate), "-----BEGIN") {
		lines := strings.Split(string(certificate), "\n")
		var body strings.Builder
		started := false
		for _, line := range lines {
			line = strings.TrimSuffix(line, "\r")
			if !started {
				started = strings.HasPrefix(line, "-----BEGIN CERTIFICATE")
				continue
			}
			if strings.HasPrefix(line, "-----END") {
				break
			}
			body.WriteString(line)
		}
		decoded, err := base64.StdEncoding.DecodeString(strings.TrimSpace(body.String()))
		if err != nil {
			return nil, false
		}
		der = decoded
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, false
	}
	key, ok := cert.PublicKey.(*rsa.PublicKey)
	if !ok {
		return nil, false
	}
	return key, true
}

// VerifyRSA verifies signature (base64) over message with the certificate's RSA key (PKCS#1
// v1.5, SHA-256, a 2048 to 8192-bit key).
func VerifyRSA(certificate, message []byte, sig string) bool {
	key, ok := publicKey(certificate)
	if !ok {
		return false
	}
	if bits := key.N.BitLen(); bits < 2048 || bits > 8192 {
		return false
	}
	decoded, err := base64.StdEncoding.DecodeString(strings.TrimSpace(sig))
	if err != nil {
		return false
	}
	digest := sha256.Sum256(message)
	return rsa.VerifyPKCS1v15(key, crypto.SHA256, digest[:], decoded) == nil
}

// Transmission is the parts of a PayPal webhook signature, from its headers.
type Transmission struct {
	ID        string // paypal-transmission-id
	Time      string // paypal-transmission-time
	Signature string // paypal-transmission-sig
	CertURL   string // paypal-cert-url
	Algorithm string // paypal-auth-algo
}

// TransmissionFromRequest reads the headers of request; missing_signature when one is missing
// or empty.
func TransmissionFromRequest(driver string, request *gateway.IncomingRequest) (*Transmission, error) {
	values := make([]string, len(Headers))
	for i, name := range Headers {
		v, ok := request.Header(name)
		v = strings.TrimSpace(v)
		if !ok || v == "" {
			return nil, gateway.ErrMissingSignature(driver)
		}
		values[i] = v
	}
	return &Transmission{ID: values[0], Time: values[1], Signature: values[2], CertURL: values[3], Algorithm: values[4]}, nil
}

func parseTime(value string) (time.Time, bool) {
	t, err := time.Parse(time.RFC3339, value)
	return t, err == nil
}

func absDiff(a, b int64) uint64 {
	if a >= b {
		return uint64(a) - uint64(b)
	}
	return uint64(b) - uint64(a)
}

// VerifyTransmission checks a delivery's headers, fetches the certificate through keys (only
// from an allowed URL) and verifies the signature over the raw body at now (Unix seconds):
// missing_signature, invalid_signature (wrong algorithm, certificate URL not allowed, bad
// signature), stale_callback, and the key store's error when the certificate can't be fetched
// (the provider retries).
func VerifyTransmission(ctx context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest, keys gateway.KeyStore, now int64) error {
	driver := config.Name
	transmission, err := TransmissionFromRequest(driver, request)
	if err != nil {
		return err
	}
	if transmission.Algorithm != AuthAlgo {
		return gateway.ErrInvalidSignature(driver)
	}
	webhookID, ok := config.Get("webhook_id")
	if !ok || webhookID == "" {
		return gateway.ErrNotConfigured(driver, "webhook_id")
	}
	window := DefaultTolerance
	if v, ok := config.Get("webhook_tolerance"); ok {
		if n, err := strconv.ParseUint(strings.TrimSpace(v), 10, 64); err == nil {
			window = n
		}
	}
	sent, ok := parseTime(transmission.Time)
	if !ok {
		return gateway.ErrInvalidSignature(driver)
	}
	if window > 0 && absDiff(now, sent.Unix()) > window {
		return gateway.ErrStaleCallback(config.Driver)
	}
	if v, _ := config.Get("verify"); v == "postback" {
		return postback(ctx, config, request, transmission, webhookID)
	}
	certURL, ok := TrustedCertURL(transmission.CertURL, certHosts(config))
	if !ok {
		return gateway.ErrInvalidSignature(driver)
	}
	certificate, err := keys.Fetch(ctx, driver, certURL)
	if err != nil {
		return err
	}
	ids := []string{webhookID}
	if config.Mode == gateway.Sandbox {
		if v, _ := config.Get("accept_simulator"); v == "true" || v == "1" {
			ids = append(ids, SimulatorWebhookID)
		}
	}
	for _, id := range ids {
		message := SignedMessage(transmission.ID, transmission.Time, id, request.Body)
		if VerifyRSA(certificate, []byte(message), transmission.Signature) {
			return nil
		}
	}
	return gateway.ErrInvalidSignature(driver)
}

// postback asks PayPal's verify API, with the raw body spliced in as it was received.
func postback(ctx context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest, t *Transmission, webhookID string) error {
	if !utf8.Valid(request.Body) || !json.Valid(request.Body) {
		return gateway.ErrInvalidSignature(config.Name)
	}
	field := func(value string) string { return string(gateway.MustJSON(value)) }
	body := fmt.Sprintf(`{"auth_algo":%s,"cert_url":%s,"transmission_id":%s,"transmission_sig":%s,"transmission_time":%s,"webhook_id":%s,"webhook_event":%s}`,
		field(t.Algorithm), field(t.CertURL), field(t.ID), field(t.Signature), field(t.Time), field(webhookID), request.Body)
	response, err := call(ctx, config, func(http *gateway.HTTP, token string) (*gateway.ProviderResponse, error) {
		return http.PostRawJSON(ctx, base(config)+"/v1/notifications/verify-webhook-signature",
			[]gateway.Header{{Name: "Authorization", Value: "Bearer " + token}}, body, true)
	})
	if err != nil {
		return err
	}
	if v, _ := gateway.Text(response.Body, "/verification_status"); v == "SUCCESS" {
		return nil
	}
	return gateway.ErrInvalidSignature(config.Name)
}

type cachedToken struct {
	token   string
	expires int64
}

// Cached OAuth tokens, by base URL, client id and a hash of the secret.
var (
	tokensMu sync.Mutex
	tokens   = map[string]cachedToken{}
)

func errorFields(body any) (string, string) {
	code, _ := gateway.FirstText(body, "/details/0/issue", "/name", "/error")
	message, _ := gateway.FirstText(body, "/details/0/description", "/message", "/error_description")
	return code, message
}

// issue is the issue code of a PayPal error response.
func issue(response *gateway.ProviderResponse) string {
	code, _ := gateway.FirstText(response.Body, "/details/0/issue", "/name")
	return code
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

func links(value any) []any {
	m, ok := value.(map[string]any)
	if !ok {
		return nil
	}
	list, _ := m["links"].([]any)
	return list
}

func payerAction(order any) (string, bool) {
	for _, link := range links(order) {
		if rel := textOr(link, "/rel"); rel == "payer-action" || rel == "approve" {
			return gateway.Text(link, "/href")
		}
	}
	return "", false
}

// OrderStatus is the status of an order (with its first capture, when there is one).
func OrderStatus(order any) gateway.Status {
	if capture, ok := gateway.Pointer(order, "/purchase_units/0/payments/captures/0"); ok {
		return CaptureStatus(textOr(capture, "/status"))
	}
	if textOr(order, "/status") == "VOIDED" {
		return gateway.StatusCancelled
	}
	return gateway.StatusPending
}

// CaptureStatus is the status of a capture.
func CaptureStatus(status string) gateway.Status {
	switch status {
	case "COMPLETED":
		return gateway.StatusPaid
	case "DECLINED", "FAILED":
		return gateway.StatusFailed
	case "PARTIALLY_REFUNDED":
		return gateway.StatusPartiallyRefunded
	case "REFUNDED":
		return gateway.StatusRefunded
	}
	return gateway.StatusPending
}

// readOrder is an inquiry from an order.
func readOrder(ctx context.Context, config *gateway.DriverConfig, order any, payment *gateway.PaymentRef) *gateway.Inquiry {
	statusName := textOr(order, "/status")
	capture, hasCapture := gateway.Pointer(order, "/purchase_units/0/payments/captures/0")
	status := OrderStatus(order)
	raw := statusName
	if hasCapture {
		raw = statusName + ":" + textOr(capture, "/status")
		if reason, ok := gateway.Text(capture, "/status_details/reason"); ok {
			raw += ":" + reason
		}
	}
	// An order nobody approved in time is expired.
	if !hasCapture && (statusName == "CREATED" || statusName == "PAYER_ACTION_REQUIRED" || statusName == "SAVED") {
		if created, ok := gateway.Text(order, "/create_time"); ok {
			if t, ok := parseTime(created); ok {
				limit := int64(3 * 3600)
				if v, ok := config.Get("expires_in"); ok {
					if n, err := strconv.ParseInt(strings.TrimSpace(v), 10, 64); err == nil {
						limit = n
					}
				}
				if gateway.Now(ctx).Unix()-t.Unix() > limit {
					status = gateway.StatusExpired
				}
			}
		}
	}
	inquiry := gateway.NewInquiry(status, raw)
	inquiry.Reference = text(order, "/purchase_units/0/custom_id")
	if inquiry.Reference == nil {
		inquiry.Reference = gateway.Ptr(payment.Reference)
	}
	inquiry.ProviderReference = text(order, "/id")
	inquiry.Method = gateway.Ptr(gateway.Simple(gateway.MethodPayPal))
	if statusName == "APPROVED" && !hasCapture {
		inquiry.Completion = gateway.Ptr(gateway.CompletionCapture)
	}
	if hasCapture {
		inquiry.TransactionID = text(capture, "/id")
		if status == gateway.StatusPaid || status == gateway.StatusPartiallyRefunded || status == gateway.StatusRefunded {
			inquiry.Amount = moneyAt(capture, "/amount")
			inquiry.Settled = moneyAt(capture, "/seller_receivable_breakdown/net_amount")
		}
		if status == gateway.StatusPartiallyRefunded || status == gateway.StatusRefunded {
			var refunded int64
			if list, ok := gateway.Pointer(order, "/purchase_units/0/payments/refunds"); ok {
				items, _ := list.([]any)
				for _, r := range items {
					if textOr(r, "/status") != "COMPLETED" {
						continue
					}
					if m := moneyAt(r, "/amount"); m != nil {
						refunded += m.Minor
					}
				}
			}
			if inquiry.Amount != nil && refunded > 0 {
				m := gateway.NewMoney(refunded, inquiry.Amount.Currency)
				inquiry.Refunded = &m
			}
		}
	}
	inquiry.PayerCountry = firstText(order, "/payer/address/country_code", "/payment_source/paypal/address/country_code")
	if vault, ok := gateway.Pointer(order, "/payment_source/paypal/attributes/vault"); ok && textOr(vault, "/status") == "VAULTED" {
		if id, ok := gateway.Text(vault, "/id"); ok {
			card := gateway.NewCardToken(id)
			card.Kind = "paypal"
			card.ProviderCustomer = text(vault, "/customer/id")
			inquiry.Card = card
		}
	}
	inquiry.Raw = gateway.NewHTTP(config).Redact(order)
	return inquiry
}

// token is a bearer token, from the cache unless fresh.
func token(ctx context.Context, config *gateway.DriverConfig, fresh bool) (string, error) {
	clientID, err := config.Secret("client_id")
	if err != nil {
		return "", err
	}
	secret, err := config.Secret("client_secret")
	if err != nil {
		return "", err
	}
	// Client ids aren't secret: the cache is keyed by the secret too, so a config with someone
	// else's client id and a wrong secret never borrows their token.
	key := base(config) + "|" + clientID + "|" + signature.SHA256Hex([]byte(secret))
	now := gateway.Now(ctx).Unix()
	if !fresh {
		tokensMu.Lock()
		cached, ok := tokens[key]
		tokensMu.Unlock()
		if ok && cached.expires > now {
			return cached.token, nil
		}
	}
	basic := base64.StdEncoding.EncodeToString([]byte(clientID + ":" + secret))
	http := gateway.NewHTTP(config)
	response, err := http.PostForm(ctx, base(config)+"/v1/oauth2/token",
		[]gateway.Header{{Name: "Authorization", Value: "Basic " + basic}},
		[]gateway.QueryPair{{Name: "grant_type", Value: "client_credentials"}})
	if err != nil {
		return "", err
	}
	if response.Status == 401 {
		return "", gateway.ErrNotConfigured(config.Name, "valid client_id/client_secret (PayPal refused them)")
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return "", err
	}
	access, ok := gateway.Text(response.Body, "/access_token")
	if !ok {
		return "", gateway.ErrDecode(config.Name, "no access token")
	}
	lifetime := int64(3600)
	if v, ok := gateway.Pointer(response.Body, "/expires_in"); ok {
		if n, isNumber := v.(json.Number); isNumber {
			if i, err := strconv.ParseInt(n.String(), 10, 64); err == nil {
				lifetime = i
			}
		}
	}
	tokensMu.Lock()
	tokens[key] = cachedToken{token: access, expires: now + max(lifetime-300, 60)}
	tokensMu.Unlock()
	return access, nil
}

// call sends a request with a bearer token; a 401 (PayPal refused before acting) refreshes the
// token and retries once.
func call(ctx context.Context, config *gateway.DriverConfig, send func(http *gateway.HTTP, token string) (*gateway.ProviderResponse, error)) (*gateway.ProviderResponse, error) {
	t, err := token(ctx, config, false)
	if err != nil {
		return nil, err
	}
	response, err := send(gateway.NewHTTP(config), t)
	if err != nil {
		return nil, err
	}
	if response.Status != 401 {
		return response, nil
	}
	if t, err = token(ctx, config, true); err != nil {
		return nil, err
	}
	return send(gateway.NewHTTP(config), t)
}

func getOrder(ctx context.Context, config *gateway.DriverConfig, id string) (any, error) {
	url := base(config) + "/v2/checkout/orders/" + id
	response, err := call(ctx, config, func(http *gateway.HTTP, token string) (*gateway.ProviderResponse, error) {
		return http.Get(ctx, url, []gateway.Header{{Name: "Authorization", Value: "Bearer " + token}}, nil)
	})
	if err != nil {
		return nil, err
	}
	if response, err = gateway.NewHTTP(config).Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return response.Body, nil
}

func post(ctx context.Context, config *gateway.DriverConfig, path string, body any, requestID string) (*gateway.ProviderResponse, error) {
	url := base(config) + path
	return call(ctx, config, func(http *gateway.HTTP, token string) (*gateway.ProviderResponse, error) {
		return http.PostJSON(ctx, url, []gateway.Header{
			{Name: "Authorization", Value: "Bearer " + token},
			{Name: "PayPal-Request-Id", Value: requestID},
			{Name: "Prefer", Value: "return=representation"},
		}, body)
	})
}

func truncate(s string, n int) string {
	r := []rune(s)
	if len(r) > n {
		r = r[:n]
	}
	return string(r)
}

func orderBody(config *gateway.DriverConfig, request *gateway.CheckoutRequest) (map[string]any, error) {
	value, err := AmountValue(request.Amount)
	if err != nil {
		return nil, err
	}
	unit := map[string]any{
		"reference_id": "default",
		"custom_id":    request.Reference,
		"invoice_id":   request.Reference,
		"amount":       map[string]any{"currency_code": request.Amount.Currency.Code(), "value": value},
	}
	if request.Description != nil {
		unit["description"] = truncate(*request.Description, 127)
	}
	locale := "en-US"
	if request.Language == gateway.Arabic {
		locale = "ar-EG"
	}
	experience := map[string]any{
		"user_action":         "PAY_NOW",
		"shipping_preference": "NO_SHIPPING",
		"locale":              locale,
	}
	if request.ReturnURL != nil {
		u := *request.ReturnURL
		separator := "?"
		if strings.Contains(u, "?") {
			separator = "&"
		}
		experience["return_url"] = u
		experience["cancel_url"] = u + separator + "cancelled=1"
	}
	if brand, ok := config.Get("brand_name"); ok {
		experience["brand_name"] = truncate(brand, 127)
	}
	paypal := map[string]any{"experience_context": experience}
	if v, _ := config.Get("vault"); request.OptionBool("save_card") && (v == "true" || v == "1") {
		attributes := map[string]any{
			"vault": map[string]any{
				"store_in_vault":                 "ON_SUCCESS",
				"usage_type":                     "MERCHANT",
				"customer_type":                  "CONSUMER",
				"permit_multiple_payment_tokens": false,
			},
		}
		if customer, ok := request.Options["provider_customer"].(string); ok {
			attributes["customer"] = map[string]any{"id": customer}
		}
		paypal["attributes"] = attributes
	}
	return map[string]any{
		"intent":         "CAPTURE",
		"purchase_units": []any{unit},
		"payment_source": map[string]any{"paypal": paypal},
	}, nil
}

// Gateway is the PayPal driver.
type Gateway struct{ gateway.Base }

// New is the `paypal` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "paypal"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets: []string{"client_id", "client_secret"},
		Options: []string{"webhook_id", "base_url", "verify", "cert_hosts", "webhook_tolerance",
			"accept_simulator", "brand_name", "expires_in", "vault", "account_country"},
		Required: []string{"client_id", "client_secret", "webhook_id"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpComplete, gateway.OpWebhook, gateway.OpReturn, gateway.OpChargeSavedCard},
		Methods:                []string{"paypal"},
		SignatureCoversOutcome: true,
		SignedTimestamp:        true,
		PartialRefunds:         true,
		Currencies:             gateway.NewCurrencyFacts(Currencies...).Step("HUF", 100).Step("TWD", 100),
	}
}

// Checkout creates an order and returns its approval link.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	body, err := orderBody(config, request)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := post(ctx, config, "/v2/checkout/orders", body, "egypay:"+request.Reference+":create")
	if err != nil {
		return nil, err
	}
	if issue(response) == "DUPLICATE_INVOICE_ID" {
		// An order for this reference may already exist: in doubt, never fail over.
		return nil, gateway.ErrProvider(config.Name, 409, "DUPLICATE_INVOICE_ID", "PayPal already has an order for this reference")
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	order := response.Body
	id, ok := gateway.Text(order, "/id")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "no order id")
	}
	url, ok := payerAction(order)
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "no payer-action link")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &id,
		Status:            gateway.StatusPending,
		Action:            gateway.Redirect(url),
		Amount:            request.Amount,
		RawRequest:        http.Redact(gateway.ToValue(body)),
		RawResponse:       http.Redact(order),
	}, nil
}

// Inquire reads the order.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	id, err := payment.RequireProviderReference(config.Name)
	if err != nil {
		return nil, err
	}
	order, err := getOrder(ctx, config, id)
	if err != nil {
		return nil, err
	}
	return readOrder(ctx, config, order, payment), nil
}

// Complete captures the approved order (idempotent through its request id).
func (g *Gateway) Complete(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	id, err := payment.RequireProviderReference(config.Name)
	if err != nil {
		return nil, err
	}
	response, err := post(ctx, config, "/v2/checkout/orders/"+id+"/capture", map[string]any{}, "egypay:"+payment.Reference+":complete")
	if err != nil {
		return nil, err
	}
	if response.Successful() {
		return readOrder(ctx, config, response.Body, payment), nil
	}
	code := issue(response)
	switch code {
	// Already captured (by an earlier call), or not approved yet: what the order says.
	case "ORDER_ALREADY_CAPTURED", "ORDER_NOT_APPROVED", "PAYER_ACTION_REQUIRED", "INSTRUMENT_DECLINED":
		return g.Inquire(ctx, config, payment)
	case "TRANSACTION_REFUSED", "MAX_NUMBER_OF_PAYMENT_ATTEMPTS_EXCEEDED":
		inquiry := gateway.NewInquiry(gateway.StatusFailed, code)
		inquiry.ProviderReference = &id
		inquiry.Raw = gateway.NewHTTP(config).Redact(response.Body)
		return inquiry, nil
	// Another request is completing it: in doubt, retried with the same request id.
	case "PREVIOUS_REQUEST_IN_PROGRESS", "ORDER_COMPLETION_IN_PROGRESS", "RESOURCE_CONFLICT":
		return nil, gateway.ErrProvider(config.Name, 409, code, "PayPal is still completing this order")
	}
	return nil, gateway.NewHTTP(config).ProviderError(response, errorFields)
}

// Refund refunds part or all of the order's capture.
func (g *Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	var capture string
	if payment.TransactionID != nil && *payment.TransactionID != "" {
		capture = *payment.TransactionID
	} else {
		inquiry, err := g.Inquire(ctx, config, payment)
		if err != nil {
			return nil, err
		}
		if inquiry.TransactionID == nil {
			return nil, gateway.ErrInvalidState(payment.Reference, "not captured", "refunded")
		}
		capture = *inquiry.TransactionID
	}
	value, err := AmountValue(request.Amount)
	if err != nil {
		return nil, err
	}
	body := map[string]any{
		"amount":     map[string]any{"currency_code": request.Amount.Currency.Code(), "value": value},
		"invoice_id": request.RefundReference,
	}
	if request.Reason != nil {
		body["note_to_payer"] = truncate(*request.Reason, 255)
	}
	http := gateway.NewHTTP(config)
	response, err := post(ctx, config, "/v2/payments/captures/"+capture+"/refund", body, "egypay:"+request.RefundReference+":refund")
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	status := gateway.OperationPending
	switch textOr(response.Body, "/status") {
	case "COMPLETED":
		status = gateway.OperationSucceeded
	case "FAILED", "CANCELLED":
		status = gateway.OperationFailed
	}
	return &gateway.OperationResult{Status: status, ProviderID: text(response.Body, "/id"), Amount: request.Amount,
		Raw: http.Redact(response.Body)}, nil
}

// ChargeSaved charges a vaulted PayPal wallet with a new order.
func (*Gateway) ChargeSaved(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest, card *gateway.CardToken) (*gateway.Checkout, error) {
	value, err := AmountValue(request.Amount)
	if err != nil {
		return nil, err
	}
	body := map[string]any{
		"intent": "CAPTURE",
		"purchase_units": []any{map[string]any{
			"reference_id": "default",
			"custom_id":    request.Reference,
			"invoice_id":   request.Reference,
			"amount":       map[string]any{"currency_code": request.Amount.Currency.Code(), "value": value},
		}},
		"payment_source": map[string]any{"paypal": map[string]any{"vault_id": card.Token}},
	}
	http := gateway.NewHTTP(config)
	response, err := post(ctx, config, "/v2/checkout/orders", body, "egypay:"+request.Reference+":create")
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	order := response.Body
	id, ok := gateway.Text(order, "/id")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "no order id")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &id,
		Status:            OrderStatus(order),
		Action:            gateway.AwaitApproval("paypal", nil),
		Amount:            request.Amount,
		RawRequest:        http.Redact(gateway.ToValue(body)),
		RawResponse:       http.Redact(order),
	}, nil
}

// ParseWebhook refuses: verification needs the signing certificate, so only the asynchronous
// path (VerifyWebhook) verifies.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, _ *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	return nil, gateway.ErrConfig("%s: PayPal webhooks are verified asynchronously", config.Name)
}

// VerifyWebhook verifies a delivery against PayPal's signing certificate and normalises it.
func (*Gateway) VerifyWebhook(ctx context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest, keys gateway.KeyStore) (*gateway.WebhookEvent, error) {
	if err := VerifyTransmission(ctx, config, request, keys, gateway.Now(ctx).Unix()); err != nil {
		return nil, err
	}
	event, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	parsed := parseEvent(config, event)
	if v, ok := request.Header(Headers[1]); ok {
		if t, ok := parseTime(strings.TrimSpace(v)); ok {
			parsed.SignedAt = gateway.Ptr(t.Unix())
		}
	}
	return parsed, nil
}

// ClaimsWebhook reports every PayPal transmission header.
func (*Gateway) ClaimsWebhook(request *gateway.IncomingRequest) bool {
	for _, name := range Headers {
		if _, ok := request.Header(name); !ok {
			return false
		}
	}
	return true
}

// WebhookTolerance is DefaultTolerance.
func (*Gateway) WebhookTolerance() uint64 { return DefaultTolerance }

// VerifyReturn reads the order id: PayPal returns `?token=<order id>&PayerID=…`, unsigned, so it
// only names the order.
func (*Gateway) VerifyReturn(_ context.Context, _ *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	out := &gateway.ReturnOutcome{}
	if id, ok := request.Fields()["token"]; ok && id != "" {
		out.ProviderReference = &id
	}
	return out, nil
}

// captureOfRefund is the capture id in a refund's `up` link.
func captureOfRefund(resource any) *string {
	for _, link := range links(resource) {
		if textOr(link, "/rel") != "up" {
			continue
		}
		href, ok := gateway.Text(link, "/href")
		if !ok {
			continue
		}
		if parts := strings.Split(href, "/captures/"); len(parts) > 1 {
			id := strings.TrimRight(parts[1], "/")
			return &id
		}
	}
	return nil
}

// parseEvent normalises a verified event.
func parseEvent(config *gateway.DriverConfig, event any) *gateway.WebhookEvent {
	id := textOr(event, "/id")
	kindName := textOr(event, "/event_type")
	resource, _ := gateway.Pointer(event, "/resource")
	kind, status := gateway.WebhookPayment, gateway.StatusPending
	switch {
	case kindName == "PAYMENT.CAPTURE.COMPLETED":
		status = gateway.StatusPaid
	case kindName == "PAYMENT.CAPTURE.DECLINED" || kindName == "PAYMENT.CAPTURE.DENIED":
		status = gateway.StatusFailed
	case kindName == "PAYMENT.CAPTURE.REFUNDED":
		kind, status = gateway.WebhookRefund, gateway.StatusPartiallyRefunded
	case kindName == "PAYMENT.REFUND.PENDING" || kindName == "PAYMENT.REFUND.FAILED":
		kind, status = gateway.WebhookRefund, gateway.StatusPaid
	case kindName == "PAYMENT.CAPTURE.REVERSED", strings.HasPrefix(kindName, "CUSTOMER.DISPUTE."):
		kind, status = gateway.WebhookDispute, gateway.StatusPaid
		// CHECKOUT.ORDER.APPROVED (a completion), PAYMENT.CAPTURE.PENDING and the rest are
		// pending payments.
	}
	parsed := gateway.NewWebhookEvent(config.Name, status, kindName, "paypal:"+id)
	parsed.Kind = kind
	switch {
	case kindName == "CHECKOUT.ORDER.APPROVED":
		parsed.ProviderReference = text(resource, "/id")
		parsed.Reference = text(resource, "/purchase_units/0/custom_id")
		parsed.Completion = gateway.Ptr(gateway.CompletionCapture)
		parsed.PayerCountry = text(resource, "/payer/address/country_code")
	// A reversal's resource is a refund (PayPal took the money back), like a refund's.
	case kindName == "PAYMENT.CAPTURE.REVERSED":
		parsed.TransactionID = captureOfRefund(resource)
		parsed.Reference = text(resource, "/custom_id")
		parsed.Dispute = &gateway.Dispute{ID: textOr(resource, "/id"), State: "reversed",
			Reason: firstText(resource, "/status_details/reason", "/note_to_payer")}
		parsed.Amount = moneyAt(resource, "/amount")
	case strings.HasPrefix(kindName, "CUSTOMER.DISPUTE."):
		parsed.TransactionID = text(resource, "/disputed_transactions/0/seller_transaction_id")
		parsed.Dispute = &gateway.Dispute{ID: textOr(resource, "/dispute_id"), State: textOr(resource, "/status"),
			Reason: text(resource, "/reason")}
	case kind == gateway.WebhookRefund:
		parsed.TransactionID = captureOfRefund(resource)
		parsed.Reference = text(resource, "/custom_id")
		parsed.Amount = moneyAt(resource, "/amount")
	case strings.HasPrefix(kindName, "PAYMENT.CAPTURE."):
		parsed.TransactionID = text(resource, "/id")
		parsed.ProviderReference = text(resource, "/supplementary_data/related_ids/order_id")
		parsed.Reference = text(resource, "/custom_id")
		if status == gateway.StatusPaid {
			parsed.Amount = moneyAt(resource, "/amount")
		}
	}
	parsed.Method = gateway.Ptr(gateway.Simple(gateway.MethodPayPal))
	parsed.Raw = gateway.RedactedValue(event, config.SecretValues())
	return parsed
}
