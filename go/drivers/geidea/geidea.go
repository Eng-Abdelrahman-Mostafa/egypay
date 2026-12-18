// Package geidea is the Geidea driver: Checkout v2 sessions (hosted page / JS SDK), order
// inquiry, refund, void, cancel and signed callbacks.
//
// Credentials: `api_password`. Options: `public_key` (the merchant public key), `base_url`
// (`https://api.merchant.geidea.net`; KSA and UAE have their own hosts), `checkout_url`,
// `script_url`, `refund_path`.
//
// Geidea has no separate sandbox host: test or live is decided by the credentials. The session
// id is the checkout's provider reference; the order id arrives with the callback and becomes
// the transaction id (inquiries, refunds and voids need it).
package geidea

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

const api = "https://api.merchant.geidea.net"

func base(config *gateway.DriverConfig) string { return config.BaseURL(api, api) }

// Timestamp is the timestamp format Geidea's samples send (`2/21/2024 5:16:48 AM`, UTC).
func Timestamp(ctx context.Context) string {
	return gateway.Now(ctx).UTC().Format("1/2/2006 3:04:05 PM")
}

// twoDP is a major-unit amount with exactly two decimals, as Geidea signs it.
func twoDP(value any) string {
	if m, err := gateway.MoneyFromJSONMajor(value, gateway.EGP); err == nil {
		return m.Decimal()
	}
	return gateway.ValueText(value)
}

// SessionSignature is the session request's signature:
// `base64(HMAC_SHA256(api_password, public_key + amount + currency + reference + timestamp))`.
func SessionSignature(apiPassword, publicKey, amount, currency, reference, timestamp string) string {
	return signature.HMACSHA256Base64([]byte(apiPassword),
		[]byte(publicKey+amount+currency+reference+timestamp))
}

// CallbackString is the string a callback is signed over (without the key).
func CallbackString(publicKey string, order any, timestamp string) string {
	field := func(key string) string {
		if v, ok := gateway.Pointer(order, "/"+key); ok {
			return gateway.ValueText(v)
		}
		return ""
	}
	amount := ""
	if v, ok := gateway.Pointer(order, "/amount"); ok {
		amount = twoDP(v)
	}
	return publicKey + amount + field("currency") + field("orderId") + field("status") +
		field("merchantReferenceId") + timestamp
}

// StatusOf normalises an order's `status` / `detailedStatus`.
func StatusOf(order any) (gateway.Status, string) {
	status, _ := gateway.Text(order, "/status")
	detailed, _ := gateway.Text(order, "/detailedStatus")
	raw := status
	if detailed != "" {
		raw = status + "/" + detailed
	}
	var normalised gateway.Status
	switch strings.ToLower(detailed) {
	case "paid", "captured":
		if strings.EqualFold(status, "success") {
			normalised = gateway.StatusPaid
		} else {
			normalised = gateway.StatusPending
		}
	case "authorized":
		normalised = gateway.StatusAuthorized
	case "refunded":
		normalised = gateway.StatusRefunded
	case "partiallyrefunded", "partially_refunded":
		normalised = gateway.StatusPartiallyRefunded
	case "voided", "reversed":
		normalised = gateway.StatusVoided
	case "cancelled", "canceled":
		normalised = gateway.StatusCancelled
	case "expired":
		normalised = gateway.StatusExpired
	case "failed", "declined", "authenticationfailed":
		normalised = gateway.StatusFailed
	default:
		if strings.EqualFold(status, "failed") {
			normalised = gateway.StatusFailed
		} else {
			normalised = gateway.StatusPending
		}
	}
	return normalised, raw
}

func methodOf(order any) *gateway.Method {
	kind, ok := gateway.FirstText(order, "/paymentMethod/type", "/transactions/0/paymentMethod/type",
		"/paymentMethod/brand")
	if !ok {
		return nil
	}
	var m gateway.Method
	switch kind = strings.ToLower(kind); kind {
	case "card", "visa", "mastercard":
		m = gateway.Card
	case "meeza", "meezadigital":
		m = gateway.Simple(gateway.MethodMeeza)
	case "valu":
		m = gateway.Valu
	case "applepay", "apple_pay":
		m = gateway.Simple(gateway.MethodApplePay)
	case "wallet":
		m = gateway.Wallet("any")
	default:
		m = gateway.OtherMethod(kind)
	}
	return &m
}

func moneyOf(order any) *gateway.Money {
	currency := gateway.EGP
	if code, ok := gateway.Text(order, "/currency"); ok {
		if c, err := gateway.ParseCurrency(code); err == nil {
			currency = c
		}
	}
	v, ok := gateway.Pointer(order, "/amount")
	if !ok {
		return nil
	}
	m, err := gateway.MoneyFromJSONMajor(v, currency)
	if err != nil {
		return nil
	}
	return &m
}

func text(value any, ptr string) *string {
	if t, ok := gateway.Text(value, ptr); ok {
		return &t
	}
	return nil
}

func errorFields(body any) (string, string) {
	code, _ := gateway.FirstText(body, "/detailedResponseCode", "/responseCode")
	message, _ := gateway.FirstText(body, "/detailedResponseMessage", "/responseMessage", "/title")
	return code, message
}

func basic(config *gateway.DriverConfig) ([]gateway.Header, error) {
	publicKey, err := config.Require("public_key")
	if err != nil {
		return nil, err
	}
	password, err := config.Secret("api_password")
	if err != nil {
		return nil, err
	}
	token := base64.StdEncoding.EncodeToString([]byte(publicKey + ":" + password))
	return []gateway.Header{{Name: "Authorization", Value: "Basic " + token}}, nil
}

func ensureOK(http *gateway.HTTP, response *gateway.ProviderResponse) (*gateway.ProviderResponse, error) {
	response, err := http.Ensure(response, errorFields)
	if err != nil {
		return nil, err
	}
	if code, ok := gateway.Text(response.Body, "/responseCode"); ok && code != "000" {
		return nil, http.ProviderError(response, errorFields)
	}
	return response, nil
}

// amountNumber is a decimal amount as the JSON number the reference implementation sends
// (parsed as a float: "100.00" is written 100.0).
func amountNumber(amount string) json.Number {
	return json.Number(gateway.NumberText(json.Number(amount)))
}

// Gateway is the Geidea driver.
type Gateway struct{ gateway.Base }

// New is the `geidea` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "geidea"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"api_password"},
		Options:  []string{"public_key", "base_url", "checkout_url", "script_url", "refund_path"},
		Required: []string{"api_password", "public_key"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpVoid, gateway.OpCancel, gateway.OpWebhook, gateway.OpReturn},
		Methods: []string{"card", "meeza", "bnpl", "bank_installments", "apple_pay"},
		// `detailedStatus`, which tells paid from authorised or refunded, is not signed.
		SignatureCoversOutcome: false,
		PartialRefunds:         true,
		Currencies:             gateway.NewCurrencyFacts(),
	}
}

// Checkout creates a Checkout v2 session.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	headers, err := basic(config)
	if err != nil {
		return nil, err
	}
	publicKey, err := config.Require("public_key")
	if err != nil {
		return nil, err
	}
	password, err := config.Secret("api_password")
	if err != nil {
		return nil, err
	}
	amount := request.Amount.Decimal()
	currency := request.Amount.Currency.Code()
	timestamp := Timestamp(ctx)
	sig := SessionSignature(password, publicKey, amount, currency, request.Reference, timestamp)
	body := map[string]any{
		"amount":              amountNumber(amount),
		"currency":            currency,
		"timestamp":           timestamp,
		"merchantReferenceId": request.Reference,
		"signature":           sig,
		"paymentOperation":    "Pay",
		"language":            string(request.Language),
	}
	if request.WebhookURL != nil {
		body["callbackUrl"] = *request.WebhookURL
	}
	if request.ReturnURL != nil {
		body["returnUrl"] = *request.ReturnURL
	}
	customer := request.Customer
	if customer.Email != "" || customer.Phone != "" {
		body["customer"] = map[string]any{"email": customer.Email, "phoneNumber": customer.Phone}
	}
	if len(request.Metadata) > 0 {
		body["metadata"] = map[string]any{"custom": string(gateway.MustJSON(request.Metadata))}
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/payment-intent/api/v2/direct/session", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	session, ok := gateway.Text(response.Body, "/session/id")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the session response has no session.id")
	}
	url := "https://www.merchant.geidea.net/hpp/checkout/?" + session
	if b, ok := config.Get("checkout_url"); ok {
		url = b + session
	}
	script := config.GetOr("script_url", "https://www.merchant.geidea.net/hpp/geideaCheckout.min.js")
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &session,
		Status:            gateway.StatusPending,
		Action:            gateway.HostedSession(session, url, &script, nil),
		Amount:            request.Amount,
		RawRequest:        http.Redact(gateway.ToValue(body)),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire reads the order.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	orderID, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	headers, err := basic(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.Get(ctx, base(config)+"/pgw/api/v1/direct/order/"+orderID, headers, nil)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	order, ok := gateway.Pointer(response.Body, "/order")
	if !ok {
		order = nil
	}
	status, rawStatus := StatusOf(order)
	inquiry := gateway.NewInquiry(status, rawStatus)
	inquiry.Reference = text(order, "/merchantReferenceId")
	if inquiry.Reference == nil {
		inquiry.Reference = &payment.Reference
	}
	inquiry.ProviderReference = payment.ProviderReference
	inquiry.TransactionID = text(order, "/orderId")
	inquiry.Amount = moneyOf(order)
	if v, ok := gateway.Pointer(order, "/totalRefundedAmount"); ok {
		if m, err := gateway.MoneyFromJSONMajor(v, payment.Amount.Currency); err == nil && m.Minor > 0 {
			inquiry.Refunded = &m
		}
	}
	inquiry.Method = methodOf(order)
	inquiry.Raw = http.Redact(response.Body)
	return inquiry, nil
}

// Refund refunds part or all of an order.
func (g *Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	orderID, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	publicKey, err := config.Require("public_key")
	if err != nil {
		return nil, err
	}
	password, err := config.Secret("api_password")
	if err != nil {
		return nil, err
	}
	amount := request.Amount.Decimal()
	timestamp := Timestamp(ctx)
	sig := signature.HMACSHA256Base64([]byte(password), []byte(timestamp+publicKey+amount+orderID))
	body := map[string]any{
		"orderId":      orderID,
		"refundAmount": amountNumber(amount),
		"timestamp":    timestamp,
		"signature":    sig,
	}
	path := config.GetOr("refund_path", "/pgw/api/v2/direct/refund")
	return operate(ctx, config, path, body, request.Amount)
}

// Void voids an order.
func (*Gateway) Void(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	orderID, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	// The documented void request has `orderId` (and an optional `callbackUrl`) only.
	return operate(ctx, config, "/pgw/api/v3/direct/void", map[string]any{"orderId": orderID}, payment.Amount)
}

// Cancel cancels an unpaid order.
func (*Gateway) Cancel(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	orderID, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	// `reason` is one of the documented `CancelledByUser`, `TimedOut`, `TimedOutOn3DS`.
	body := map[string]any{"orderId": orderID, "reason": "CancelledByUser"}
	return operate(ctx, config, "/pgw/api/v1/direct/cancel", body, payment.Amount)
}

func operate(ctx context.Context, config *gateway.DriverConfig, path string, body map[string]any, amount gateway.Money) (*gateway.OperationResult, error) {
	headers, err := basic(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+path, headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	var providerID *string
	if id, ok := gateway.FirstText(response.Body, "/order/orderId", "/orderId"); ok {
		providerID = &id
	}
	return &gateway.OperationResult{Status: gateway.OperationSucceeded, ProviderID: providerID,
		Amount: amount, Raw: http.Redact(response.Body)}, nil
}

// ParseWebhook verifies a callback's signature and normalises it.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	password, err := config.Secret("api_password")
	if err != nil {
		return nil, err
	}
	publicKey, err := config.Require("public_key")
	if err != nil {
		return nil, err
	}
	payload, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	received, ok := gateway.Text(payload, "/signature")
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	order, ok := gateway.Pointer(payload, "/order")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the callback has no `order`")
	}
	timestamp, _ := gateway.FirstText(payload, "/timeStamp", "/timestamp")
	expected := signature.HMACSHA256Base64([]byte(password), []byte(CallbackString(publicKey, order, timestamp)))
	if !signature.ExactEq(expected, received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	status, rawStatus := StatusOf(order)
	orderID, _ := gateway.Text(order, "/orderId")
	event := gateway.NewWebhookEvent(config.Name, status, rawStatus, orderID+":"+rawStatus)
	switch status {
	case gateway.StatusRefunded, gateway.StatusPartiallyRefunded:
		event.Kind = gateway.WebhookRefund
	case gateway.StatusVoided:
		event.Kind = gateway.WebhookVoid
	}
	event.Reference = text(order, "/merchantReferenceId")
	event.TransactionID = gateway.StrPtr(orderID)
	event.Amount = moneyOf(order)
	if event.Kind == gateway.WebhookRefund {
		if v, ok := gateway.Pointer(order, "/totalRefundedAmount"); ok {
			currency := gateway.EGP
			if event.Amount != nil {
				currency = event.Amount.Currency
			}
			if m, err := gateway.MoneyFromJSONMajor(v, currency); err == nil && m.Minor > 0 {
				event.Amount = &m
			}
		}
	}
	event.Method = methodOf(order)
	event.Raw = gateway.RedactedValue(payload, config.SecretValues())
	return event, nil
}
