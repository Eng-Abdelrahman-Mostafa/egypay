// Package paysky is the PaySky OMNI gateway driver: the PayForm Plus lightbox (there is no
// server-side create call), signed server notifications and the FilterTransactions data service.
//
// Credentials: `secret_key` (hex). Options: `merchant_id`, `terminal_id`, `script_url`,
// `inquiry_url`.
//
// The notification signature covers the amount, currency, merchant and terminal but not the
// outcome (`ActionCode`) or your reference, so the capabilities say the signature does not cover
// the outcome and the webhook pipeline confirms with an inquiry before settling. PaySky has no
// public refund or void API.
package paysky

import (
	"context"
	"encoding/hex"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

// NotificationFields are the fields a server notification's `SecureHash` covers.
var NotificationFields = []string{"Amount", "Currency", "DateTimeLocalTrxn", "MerchantId", "TerminalId"}

// SecureHash is `UPPER(hex(HMAC_SHA256(hex_decode(secret), "k1=v1&k2=v2…")))` with the fields
// sorted by name. A secret that isn't hex is a config error.
func SecureHash(secretHex string, fields map[string]string) (string, error) {
	key, err := hex.DecodeString(strings.TrimSpace(secretHex))
	if err != nil {
		return "", gateway.ErrConfig("the PaySky secret_key must be hex")
	}
	names := gateway.SortedKeys(fields)
	parts := make([]string, len(names))
	for i, name := range names {
		parts[i] = name + "=" + fields[name]
	}
	return strings.ToUpper(hex.EncodeToString(signature.HMACSHA256(key, []byte(strings.Join(parts, "&"))))), nil
}

func scriptURL(config *gateway.DriverConfig) string {
	if v, ok := config.Get("script_url"); ok {
		return v
	}
	if config.Mode.IsLive() {
		return "https://cube.paysky.io:6006/js/LightBox.js"
	}
	return "https://grey.paysky.io:9006/invchost/JS/LightBox.js"
}

func inquiryURL(config *gateway.DriverConfig) string {
	if v, ok := config.Get("inquiry_url"); ok {
		return v
	}
	if config.Mode.IsLive() {
		return "https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions"
	}
	return "https://grey.paysky.io/cube/paylink.svc/api/FilterTransactions"
}

func currencyOf(code string, ok bool) gateway.Currency {
	if !ok {
		return gateway.EGP
	}
	if n, err := strconv.ParseUint(code, 10, 16); err == nil {
		if c, found := gateway.CurrencyFromNumeric(int(n)); found {
			return c
		}
	}
	if c, err := gateway.ParseCurrency(code); err == nil {
		return c
	}
	return gateway.EGP
}

func methodOf(paidThrough string) gateway.Method {
	switch lower := strings.ToLower(paidThrough); lower {
	case "card":
		return gateway.Card
	case "tahweel", "wallet":
		return gateway.Wallet("any")
	case "mvisa", "qr":
		return gateway.Simple(gateway.MethodMeeza)
	default:
		return gateway.OtherMethod(lower)
	}
}

func messageField(body any) (string, string) {
	message, _ := gateway.FirstText(body, "/Message")
	return "", message
}

func firstNonEmpty(fields map[string]string, keys ...string) *string {
	for _, key := range keys {
		if v, ok := fields[key]; ok && v != "" && v != "null" {
			return &v
		}
	}
	return nil
}

// Gateway is the PaySky driver.
type Gateway struct{ gateway.Base }

// New is the `paysky` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "paysky"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"secret_key"},
		Options:  []string{"merchant_id", "terminal_id", "script_url", "inquiry_url"},
		Required: []string{"secret_key", "merchant_id", "terminal_id"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpWebhook},
		Methods:    []string{"card", "wallet", "meeza"},
		Currencies: gateway.NewCurrencyFacts(),
	}
}

// Checkout returns the signed lightbox parameters.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	secret, err := config.Secret("secret_key")
	if err != nil {
		return nil, err
	}
	merchant, err := config.Require("merchant_id")
	if err != nil {
		return nil, err
	}
	terminal, err := config.Require("terminal_id")
	if err != nil {
		return nil, err
	}
	when := gateway.Now(ctx).Format("200601021504")
	amount := strconv.FormatInt(request.Amount.Minor, 10)
	hash, err := SecureHash(secret, map[string]string{
		"Amount":            amount,
		"DateTimeLocalTrxn": when,
		"MerchantId":        merchant,
		"MerchantReference": request.Reference,
		"TerminalId":        terminal,
	})
	if err != nil {
		return nil, err
	}
	params := map[string]any{
		"MID":               merchant,
		"TID":               terminal,
		"AmountTrxn":        amount,
		"MerchantReference": request.Reference,
		"TrxDateTime":       when,
		"SecureHash":        hash,
	}
	raw := make(map[string]any, len(params))
	for k, v := range params {
		raw[k] = v
	}
	return &gateway.Checkout{
		Provider:    config.Name,
		Reference:   request.Reference,
		Status:      gateway.StatusPending,
		Action:      gateway.Lightbox(scriptURL(config), params),
		Amount:      request.Amount,
		RawRequest:  gateway.RedactedValue(raw, config.SecretValues()),
		RawResponse: nil,
	}, nil
}

// Inquire searches FilterTransactions for the payment's reference.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	secret, err := config.Secret("secret_key")
	if err != nil {
		return nil, err
	}
	merchant, err := config.Require("merchant_id")
	if err != nil {
		return nil, err
	}
	terminal, err := config.Require("terminal_id")
	if err != nil {
		return nil, err
	}
	when := gateway.Now(ctx).Format("060102150405")
	hash, err := SecureHash(secret, map[string]string{
		"DateTimeLocalTrxn": when,
		"MerchantId":        merchant,
		"TerminalId":        terminal,
	})
	if err != nil {
		return nil, err
	}
	body := map[string]any{
		"MerchantReference": payment.Reference,
		"TerminalId":        terminal,
		"MerchantId":        merchant,
		"DisplayLength":     "10",
		"DisplayStart":      "0",
		"DateTimeLocalTrxn": when,
		"SecureHash":        hash,
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSONReadOnly(ctx, inquiryURL(config), nil, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, messageField); err != nil {
		return nil, err
	}
	if v, ok := gateway.Pointer(response.Body, "/Success"); ok {
		if b, isBool := v.(bool); isBool && !b {
			return nil, http.ProviderError(response, messageField)
		}
	}
	var transactions []any
	if days, ok := gateway.Pointer(response.Body, "/Transactions"); ok {
		list, _ := days.([]any)
		for _, day := range list {
			entries := []any{day}
			if inner, ok := gateway.Pointer(day, "/DateTransactions"); ok {
				if arr, isArr := inner.([]any); isArr {
					entries = arr
				}
			}
			for _, t := range entries {
				if ref, ok := gateway.Text(t, "/MerchantReference"); ok && ref == payment.Reference {
					transactions = append(transactions, t)
				}
			}
		}
	}
	var chosen any
	found := false
	for _, t := range transactions {
		if s, ok := gateway.Text(t, "/Status"); ok && strings.EqualFold(s, "approved") {
			chosen, found = t, true
			break
		}
	}
	if !found && len(transactions) > 0 {
		chosen, found = transactions[0], true
	}
	var inquiry *gateway.Inquiry
	if found {
		statusText, _ := gateway.Text(chosen, "/Status")
		kind, _ := gateway.Text(chosen, "/TransType")
		kind = strings.ToLower(kind)
		var status gateway.Status
		switch {
		case !strings.EqualFold(statusText, "approved"):
			status = gateway.StatusFailed
		case strings.Contains(kind, "refund"):
			status = gateway.StatusRefunded
		case strings.Contains(kind, "void") || strings.Contains(kind, "reverse"):
			status = gateway.StatusVoided
		default:
			status = gateway.StatusPaid
		}
		inquiry = gateway.NewInquiry(status, statusText+":"+kind)
		if amount, ok := gateway.Text(chosen, "/Amnt"); ok {
			if minor, err := strconv.ParseInt(amount, 10, 64); err == nil {
				m := gateway.NewMoney(minor, currencyOf(gateway.Text(chosen, "/Currency")))
				inquiry.Amount = &m
			}
		}
		if id, ok := gateway.FirstText(chosen, "/RRN", "/ReceiptNo", "/STAN"); ok {
			inquiry.TransactionID = &id
		}
	} else {
		inquiry = gateway.NewInquiry(gateway.StatusPending, "not_found")
	}
	inquiry.Reference = &payment.Reference
	inquiry.Raw = http.Redact(response.Body)
	return inquiry, nil
}

// ParseWebhook verifies a server notification's `SecureHash` and normalises it.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	secret, err := config.Secret("secret_key")
	if err != nil {
		return nil, err
	}
	fields := request.Fields()
	received, ok := fields["SecureHash"]
	if !ok || received == "" {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	signed := make(map[string]string, len(NotificationFields))
	for _, key := range NotificationFields {
		signed[key] = fields[key]
	}
	expected, err := SecureHash(secret, signed)
	if err != nil {
		return nil, err
	}
	if !signature.HexEq(expected, received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	// A valid notification for another merchant or terminal is not ours.
	if mid, ok := config.Get("merchant_id"); ok {
		if got, present := fields["MerchantId"]; present && got != mid {
			return nil, gateway.ErrInvalidSignature(config.Name)
		}
	}
	if tid, ok := config.Get("terminal_id"); ok {
		if got, present := fields["TerminalId"]; present && got != tid {
			return nil, gateway.ErrInvalidSignature(config.Name)
		}
	}
	action := fields["ActionCode"]
	txnType, ok := fields["TxnType"]
	if !ok {
		txnType = "1"
	}
	kind, status := gateway.WebhookPayment, gateway.StatusFailed
	if action == "00" {
		switch txnType {
		case "2":
			kind, status = gateway.WebhookRefund, gateway.StatusRefunded
		case "3":
			kind, status = gateway.WebhookVoid, gateway.StatusVoided
		case "4":
			kind, status = gateway.WebhookVoid, gateway.StatusPaid
		default:
			kind, status = gateway.WebhookPayment, gateway.StatusPaid
		}
	}
	system := ""
	if s := firstNonEmpty(fields, "SystemReference", "NetworkReference"); s != nil {
		system = *s
	}
	event := gateway.NewWebhookEvent(config.Name, status, action+":"+txnType,
		system+":"+fields["DateTimeLocalTrxn"]+":"+txnType+":"+action)
	event.Kind = kind
	event.Reference = firstNonEmpty(fields, "MerchantReference")
	event.TransactionID = gateway.StrPtr(system)
	if amount, ok := fields["Amount"]; ok {
		if minor, err := strconv.ParseInt(amount, 10, 64); err == nil {
			code, present := fields["Currency"]
			m := gateway.NewMoney(minor, currencyOf(code, present))
			event.Amount = &m
		}
	}
	if paid, ok := fields["PaidThrough"]; ok {
		m := methodOf(paid)
		event.Method = &m
	}
	raw := make(map[string]any, len(fields))
	for k, v := range fields {
		raw[k] = v
	}
	event.Raw = gateway.RedactedValue(raw, config.SecretValues())
	return event, nil
}

// WebhookAck is the acknowledgement PaySky expects.
func (*Gateway) WebhookAck() gateway.WebhookAck {
	return gateway.WebhookAck{Status: 200, ContentType: "application/json",
		Body: `{"Message":"Success","Success":true}`}
}

// SignedNotification is the notification fields a test or a replay tool signs, as a JSON
// object with its `SecureHash`.
func SignedNotification(secretHex string, fields [][2]string) (map[string]any, error) {
	out := make(map[string]any, len(fields)+1)
	for _, f := range fields {
		out[f[0]] = f[1]
	}
	signed := make(map[string]string, len(NotificationFields))
	for _, key := range NotificationFields {
		if v, ok := out[key]; ok {
			signed[key] = gateway.ValueText(v)
		} else {
			signed[key] = ""
		}
	}
	hash, err := SecureHash(secretHex, signed)
	if err != nil {
		return nil, err
	}
	out["SecureHash"] = hash
	return out, nil
}
