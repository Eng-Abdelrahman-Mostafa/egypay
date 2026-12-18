// Package fawaterak is the Fawaterak driver: `invoiceInitPay` (cards, wallets, Fawry, Meeza,
// Aman, Masary), invoice lookup and `hashKey` webhooks.
//
// Credentials: `api_key` (also the "vendor key" webhooks are signed with). Options: `base_url`
// (`https://staging.fawaterk.com` / `https://app.fawaterk.com`), `method_ids` (which Fawaterak
// `payment_method_id` serves each method: `card=2,fawry=3,meeza=4,wallet=4,aman=…,masary=…`).
//
// The webhook `hashKey` covers the invoice id, key and payment method but not the status or the
// amount, so the capabilities say the signature does not cover the outcome and the webhook
// pipeline settles only from `getInvoiceData`. Fawaterak has no public refund or void API, and
// no call listing its methods (ProviderMethods is empty).
package fawaterak

import (
	"context"
	"encoding/json"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

const defaultMethodIDs = "card=2,fawry=3,meeza=4,wallet=4"

func base(config *gateway.DriverConfig) string {
	return config.BaseURL("https://staging.fawaterk.com", "https://app.fawaterk.com")
}

// PaidHashString is the string a paid webhook's `hashKey` is computed over.
func PaidHashString(invoiceID, invoiceKey, paymentMethod string) string {
	return "InvoiceId=" + invoiceID + "&InvoiceKey=" + invoiceKey + "&PaymentMethod=" + paymentMethod
}

// ExpiryHashString is the string a cancellation/expiry webhook's `hashKey` is computed over.
func ExpiryHashString(referenceID, paymentMethod string) string {
	return "referenceId=" + referenceID + "&PaymentMethod=" + paymentMethod
}

// idValue is an id as a JSON integer when it is one, else as a string.
func idValue(id string) any {
	if _, err := strconv.ParseInt(id, 10, 64); err == nil {
		return json.Number(id)
	}
	return id
}

// MethodID is the Fawaterak `payment_method_id` for a method; invalid_request when
// `method_ids` has no id for it.
func MethodID(config *gateway.DriverConfig, method gateway.Method) (any, error) {
	if method.Type == gateway.MethodOther {
		return idValue(method.Value), nil
	}
	var key string
	switch method.Type {
	case gateway.MethodCard:
		key = "card"
	case gateway.MethodFawryReference:
		key = "fawry"
	case gateway.MethodMeeza:
		key = "meeza"
	case gateway.MethodWallet:
		key = "wallet"
	case gateway.MethodKiosk:
		switch method.Network {
		case "aman":
			key = "aman"
		case "masary":
			key = "masary"
		default:
			key = "kiosk"
		}
	case gateway.MethodBnpl:
		key = "valu"
	case gateway.MethodBankInstallments:
		key = "installments"
	default:
		// apple_pay, instapay, paypal, google_pay and link share their kind's name.
		key = method.Type
	}
	for _, entry := range strings.Split(config.GetOr("method_ids", defaultMethodIDs), ",") {
		name, id, ok := strings.Cut(entry, "=")
		if ok && strings.EqualFold(strings.TrimSpace(name), key) {
			return idValue(strings.TrimSpace(id)), nil
		}
	}
	return nil, gateway.ErrInvalidRequest("no Fawaterak payment_method_id is configured for %s (set `%s=<id>` in method_ids)", method, key)
}

func errorFields(body any) (string, string) {
	message, ok := gateway.FirstText(body, "/message", "/data/message")
	if !ok {
		if v, present := gateway.Pointer(body, "/message"); present {
			message = string(gateway.MustJSON(v))
		}
	}
	code, _ := gateway.FirstText(body, "/status")
	return code, message
}

func ensureOK(http *gateway.HTTP, response *gateway.ProviderResponse) (*gateway.ProviderResponse, error) {
	response, err := http.Ensure(response, errorFields)
	if err != nil {
		return nil, err
	}
	if status, ok := gateway.Text(response.Body, "/status"); ok && status != "success" {
		return nil, http.ProviderError(response, errorFields)
	}
	return response, nil
}

func bearer(config *gateway.DriverConfig) ([]gateway.Header, error) {
	key, err := config.Secret("api_key")
	if err != nil {
		return nil, err
	}
	return []gateway.Header{{Name: "Authorization", Value: "Bearer " + key}}, nil
}

func methodOf(name string) gateway.Method {
	lower := strings.ToLower(name)
	switch {
	case strings.Contains(lower, "fawry"):
		return gateway.Simple(gateway.MethodFawryReference)
	case strings.Contains(lower, "meeza"):
		return gateway.Simple(gateway.MethodMeeza)
	case strings.Contains(lower, "aman"):
		return gateway.Aman
	case strings.Contains(lower, "masary"):
		return gateway.Masary
	case strings.Contains(lower, "wallet") || strings.Contains(lower, "vodafone"):
		return gateway.Wallet("any")
	case strings.Contains(lower, "card") || strings.Contains(lower, "visa") || strings.Contains(lower, "master"):
		return gateway.Card
	case strings.Contains(lower, "valu"):
		return gateway.Valu
	}
	return gateway.OtherMethod(lower)
}

func text(value any, ptr string) *string {
	if t, ok := gateway.Text(value, ptr); ok {
		return &t
	}
	return nil
}

// Gateway is the Fawaterak driver.
type Gateway struct{ gateway.Base }

// New is the `fawaterak` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "fawaterak"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"api_key"},
		Options:  []string{"base_url", "method_ids"},
		Required: []string{"api_key"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpWebhook},
		Methods:    []string{"card", "wallet", "fawry_reference", "meeza", "kiosk", "bnpl"},
		Currencies: gateway.NewCurrencyFacts(),
	}
}

// Checkout creates an invoice with invoiceInitPay.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	headers, err := bearer(config)
	if err != nil {
		return nil, err
	}
	method, ok := request.PrimaryMethod()
	if !ok {
		method = gateway.Card
	}
	methodID, err := MethodID(config, method)
	if err != nil {
		return nil, err
	}
	customer := request.Customer
	// The total is sent as the JSON number the decimal parses to ("100.00" is written 100.0).
	cartTotal := json.Number(gateway.NumberText(json.Number(request.Amount.Decimal())))
	redirection := map[string]any{}
	if request.ReturnURL != nil {
		for _, key := range []string{"successUrl", "failUrl", "pendingUrl"} {
			redirection[key] = *request.ReturnURL
		}
	}
	if request.WebhookURL != nil {
		redirection["webhookUrl"] = *request.WebhookURL
	}
	address := "NA"
	if customer.Street != nil {
		address = *customer.Street
	}
	items := request.ItemsOrTotal()
	cartItems := make([]any, 0, len(items))
	for _, item := range items {
		cartItems = append(cartItems, map[string]any{
			"name":     item.Name,
			"price":    item.UnitPrice.Decimal(),
			"quantity": strconv.FormatUint(uint64(item.Quantity), 10),
		})
	}
	body := map[string]any{
		"payment_method_id": methodID,
		"cartTotal":         cartTotal,
		"currency":          request.Amount.Currency.Code(),
		"customer": map[string]any{
			"first_name": customer.FirstNameOrNA(),
			"last_name":  customer.LastNameOrNA(),
			"email":      customer.Email,
			"phone":      customer.Phone,
			"address":    address,
		},
		"redirectionUrls": redirection,
		"cartItems":       cartItems,
		"payLoad":         map[string]any{"reference": request.Reference},
	}
	if method.Type == gateway.MethodWallet {
		phone := customer.Phone
		if v, ok := request.OptionString("wallet_phone"); ok {
			phone = v
		}
		body["mobileWalletNumber"] = phone
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/api/v2/invoiceInitPay", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	data, _ := gateway.Pointer(response.Body, "/data")
	invoice, ok := gateway.Text(data, "/invoice_id")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the response has no invoice_id")
	}
	payment, _ := gateway.Pointer(data, "/payment_data")
	referenceCode := func(pointer, network, qr string) (gateway.Action, bool) {
		code, ok := gateway.Text(payment, pointer)
		if !ok {
			return gateway.Action{}, false
		}
		var qrCode *string
		if qr != "" {
			qrCode = text(payment, qr)
		}
		return gateway.ReferenceCode(code, network, text(payment, "/expireDate"), qrCode), true
	}
	var action gateway.Action
	if url, ok := gateway.Text(payment, "/redirectTo"); ok {
		action = gateway.Redirect(url)
	} else if a, ok := referenceCode("/fawryCode", "fawry", ""); ok {
		action = a
	} else if a, ok := referenceCode("/meezaReference", "meeza", "/meezaQrCode"); ok {
		action = a
	} else if a, ok := referenceCode("/amanCode", "aman", ""); ok {
		action = a
	} else if a, ok := referenceCode("/masaryCode", "masary", ""); ok {
		action = a
	} else {
		return nil, gateway.ErrDecode(config.Name, "payment_data has no redirect URL or payment code")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &invoice,
		Status:            gateway.StatusPending,
		Action:            action,
		Amount:            request.Amount,
		RawRequest:        http.Redact(gateway.ToValue(body)),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire reads the invoice with getInvoiceData.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	invoice, err := payment.RequireProviderReference(config.Name)
	if err != nil {
		return nil, err
	}
	headers, err := bearer(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.Get(ctx, base(config)+"/api/v2/getInvoiceData/"+invoice, headers, nil)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	data, _ := gateway.Pointer(response.Body, "/data")
	paid := false
	if v, ok := gateway.Pointer(data, "/paid"); ok {
		switch t := v.(type) {
		case json.Number:
			n, err := strconv.ParseInt(t.String(), 10, 64)
			paid = err == nil && n == 1
		case bool:
			paid = t
		case string:
			paid = t == "1" || strings.EqualFold(t, "true")
		}
	}
	rawStatus, ok := gateway.Text(data, "/status_text")
	if !ok {
		rawStatus = "unpaid"
		if paid {
			rawStatus = "paid"
		}
	}
	status := gateway.StatusPending
	if paid {
		status = gateway.StatusPaid
	} else {
		switch strings.ToLower(rawStatus) {
		case "expired":
			status = gateway.StatusExpired
		case "canceled", "cancelled":
			status = gateway.StatusCancelled
		case "failed":
			status = gateway.StatusFailed
		case "refunded":
			status = gateway.StatusRefunded
		}
	}
	inquiry := gateway.NewInquiry(status, rawStatus)
	inquiry.Reference = &payment.Reference
	inquiry.ProviderReference = &invoice
	if id, ok := gateway.FirstText(data, "/referenceNumber", "/invoice_transaction_id"); ok {
		inquiry.TransactionID = &id
	}
	currency := payment.Amount.Currency
	if code, ok := gateway.Text(data, "/currency"); ok {
		if c, err := gateway.ParseCurrency(code); err == nil {
			currency = c
		}
	}
	if total, ok := gateway.Pointer(data, "/total"); ok {
		if m, err := gateway.MoneyFromJSONMajor(total, currency); err == nil {
			inquiry.Amount = &m
		}
	}
	if name, ok := gateway.Text(data, "/payment_method"); ok {
		m := methodOf(name)
		inquiry.Method = &m
	}
	inquiry.Raw = http.Redact(response.Body)
	return inquiry, nil
}

// ParseWebhook verifies a webhook's `hashKey` and normalises it.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	key, err := config.Secret("api_key")
	if err != nil {
		return nil, err
	}
	// Fawaterak posts JSON only to URLs containing `_json`; otherwise the same fields arrive as
	// a form.
	var payload any
	if v, err := request.JSON(config.Name); err == nil {
		if m, ok := v.(map[string]any); ok {
			payload = m
		}
	}
	if payload == nil {
		form := request.Form()
		if len(form) == 0 {
			return nil, gateway.ErrMissingSignature(config.Name)
		}
		m := make(map[string]any, len(form))
		for _, p := range form {
			m[p.Name] = p.Value
		}
		payload = m
	}
	received, ok := gateway.Text(payload, "/hashKey")
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	if invoice, ok := gateway.Text(payload, "/invoice_id"); ok {
		invoiceKey, _ := gateway.Text(payload, "/invoice_key")
		method, _ := gateway.Text(payload, "/payment_method")
		expected := signature.HMACSHA256Hex([]byte(key), []byte(PaidHashString(invoice, invoiceKey, method)))
		if !signature.HexEq(expected, received) {
			return nil, gateway.ErrInvalidSignature(config.Name)
		}
		rawStatus, _ := gateway.Text(payload, "/invoice_status")
		status := gateway.StatusPending
		switch strings.ToLower(rawStatus) {
		case "paid":
			status = gateway.StatusPaid
		case "expired":
			status = gateway.StatusExpired
		case "canceled", "cancelled", "unpaid":
			status = gateway.StatusCancelled
		case "failed":
			status = gateway.StatusFailed
		}
		// Only signed fields locate the payment: the invoice id. The status is a hint the
		// pipeline confirms with getInvoiceData.
		event := gateway.NewWebhookEvent(config.Name, status, rawStatus, invoice+":"+rawStatus)
		event.ProviderReference = &invoice
		event.TransactionID = text(payload, "/referenceNumber")
		m := methodOf(method)
		event.Method = &m
		event.Raw = gateway.RedactedValue(payload, config.SecretValues())
		return event, nil
	}
	if referenceID, ok := gateway.Text(payload, "/referenceId"); ok {
		method, _ := gateway.FirstText(payload, "/paymentMethod", "/payment_method")
		expected := signature.HMACSHA256Hex([]byte(key), []byte(ExpiryHashString(referenceID, method)))
		if !signature.HexEq(expected, received) {
			return nil, gateway.ErrInvalidSignature(config.Name)
		}
		rawStatus, ok := gateway.Text(payload, "/status")
		if !ok {
			rawStatus = "EXPIRED"
		}
		status := gateway.StatusCancelled
		if strings.EqualFold(rawStatus, "EXPIRED") {
			status = gateway.StatusExpired
		}
		event := gateway.NewWebhookEvent(config.Name, status, rawStatus, referenceID+":"+rawStatus)
		event.TransactionID = &referenceID
		m := methodOf(method)
		event.Method = &m
		event.Raw = gateway.RedactedValue(payload, config.SecretValues())
		return event, nil
	}
	// A failed notification with a `hashKey` is verified above like a paid one (the docs give it
	// the same formula); refund notifications carry no signature at all: reject them.
	return nil, gateway.ErrMissingSignature(config.Name)
}
