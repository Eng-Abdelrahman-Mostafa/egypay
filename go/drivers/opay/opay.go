// Package opay is the OPay Egypt driver: the cashier (hosted checkout), payment status, refunds
// and signed callbacks.
//
// Credentials: `secret_key` (signs status/refund calls and callbacks). Options: `public_key`,
// `merchant_id`, `base_url` (`https://sandboxapi.opaycheckout.com` /
// `https://api.opaycheckout.com`), `refund_path`, `country` (`EG`).
package opay

import (
	"context"
	"encoding/json"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func base(config *gateway.DriverConfig) string {
	return config.BaseURL("https://sandboxapi.opaycheckout.com", "https://api.opaycheckout.com")
}

func country(config *gateway.DriverConfig) string { return config.GetOr("country", "EG") }

func refundedFlag(payload any) bool {
	v, _ := gateway.Pointer(payload, "/refunded")
	switch t := v.(type) {
	case bool:
		return t
	case string:
		return t == "true" || t == "t"
	}
	return false
}

// CallbackString is the string a callback is signed over.
func CallbackString(payload any) string {
	field := func(key string) string {
		if v, ok := gateway.Pointer(payload, "/"+key); ok {
			return gateway.ValueText(v)
		}
		return ""
	}
	refunded := "f"
	if refundedFlag(payload) {
		refunded = "t"
	}
	return `{Amount:"` + field("amount") + `",Currency:"` + field("currency") + `",Reference:"` +
		field("reference") + `",Refunded:` + refunded + `,Status:"` + field("status") +
		`",Timestamp:"` + field("timestamp") + `",Token:"` + field("token") + `",TransactionID:"` +
		field("transactionId") + `"}`
}

// StatusOf normalises an OPay status.
func StatusOf(raw string) gateway.Status {
	switch strings.ToUpper(raw) {
	case "SUCCESS":
		return gateway.StatusPaid
	case "FAIL", "FAILED":
		return gateway.StatusFailed
	case "CLOSE", "CLOSED":
		return gateway.StatusExpired
	case "CANCEL", "CANCELLED":
		return gateway.StatusCancelled
	}
	return gateway.StatusPending
}

func payMethod(method gateway.Method) (string, bool) {
	switch method.Type {
	case gateway.MethodCard, gateway.MethodMeeza:
		return "BankCard", true
	case gateway.MethodFawryReference, gateway.MethodKiosk:
		return "ReferenceCode", true
	case gateway.MethodBnpl:
		switch method.Provider {
		case "valu":
			return "VALU", true
		case "shahry":
			return "Shahry", true
		}
	case gateway.MethodWallet:
		if method.Provider == "vodafone_cash" {
			return "VodafoneCash", true
		}
		return "MWALLET", true
	case gateway.MethodBankInstallments:
		return "BankInstallment", true
	}
	return "", false
}

func methodOf(instrument string) gateway.Method {
	switch strings.ToUpper(instrument) {
	case "BANKCARD", "CARD":
		return gateway.Card
	case "REFERENCECODE":
		return gateway.Kiosk("any")
	case "VALU":
		return gateway.Valu
	case "SHAHRY":
		return gateway.Bnpl("shahry")
	case "VODAFONECASH":
		return gateway.VodafoneCash
	case "MWALLET", "BALANCEPAYMENT":
		return gateway.Wallet("any")
	case "BANKINSTALLMENT":
		return gateway.Simple(gateway.MethodBankInstallments)
	}
	return gateway.OtherMethod(strings.ToLower(strings.ToUpper(instrument)))
}

func errorFields(body any) (string, string) {
	code, _ := gateway.FirstText(body, "/code")
	message, _ := gateway.FirstText(body, "/message")
	return code, message
}

func ensureOK(http *gateway.HTTP, response *gateway.ProviderResponse) (*gateway.ProviderResponse, error) {
	response, err := http.Ensure(response, errorFields)
	if err != nil {
		return nil, err
	}
	if code, ok := gateway.Text(response.Body, "/code"); ok && code != "00000" {
		return nil, http.ProviderError(response, errorFields)
	}
	return response, nil
}

func text(value any, ptr string) *string {
	if t, ok := gateway.Text(value, ptr); ok {
		return &t
	}
	return nil
}

func amountOf(value any) *gateway.Money {
	v, ok := gateway.Pointer(value, "/total")
	if !ok {
		return nil
	}
	var total int64
	switch t := v.(type) {
	case json.Number:
		n, err := strconv.ParseInt(t.String(), 10, 64)
		if err != nil {
			return nil
		}
		total = n
	case string:
		n, err := strconv.ParseInt(t, 10, 64)
		if err != nil {
			return nil
		}
		total = n
	default:
		return nil
	}
	currency := gateway.EGP
	if code, ok := gateway.Text(value, "/currency"); ok {
		if c, err := gateway.ParseCurrency(code); err == nil {
			currency = c
		}
	}
	m := gateway.NewMoney(total, currency)
	return &m
}

// Sorted is value with every object's keys in alphabetical order, at every depth. OPay signs
// the request JSON "sorted according to the alphabetical order of the request keys". Go maps
// always encode with sorted keys; Sorted also writes numbers the way the reference
// implementation prints them, so the signed text is the same.
func Sorted(value any) any { return normalised(gateway.ToValue(value)) }

func normalised(value any) any {
	switch v := value.(type) {
	case map[string]any:
		out := make(map[string]any, len(v))
		for k, entry := range v {
			out[k] = normalised(entry)
		}
		return out
	case []any:
		out := make([]any, len(v))
		for i, item := range v {
			out[i] = normalised(item)
		}
		return out
	case json.Number:
		return json.Number(gateway.NumberText(v))
	default:
		return v
	}
}

// SortedJSON is the compact JSON text of Sorted(value): the exact text OPay signs.
func SortedJSON(value any) string { return string(gateway.MustJSON(Sorted(value))) }

func signedPost(ctx context.Context, config *gateway.DriverConfig, path string, body map[string]any, readOnly bool) (*gateway.HTTP, *gateway.ProviderResponse, error) {
	secret, err := config.Secret("secret_key")
	if err != nil {
		return nil, nil, err
	}
	merchant, err := config.Require("merchant_id")
	if err != nil {
		return nil, nil, err
	}
	raw := SortedJSON(body)
	sig := signature.HMACSHA512Hex([]byte(secret), []byte(raw))
	http := gateway.NewHTTP(config)
	response, err := http.PostRawJSON(ctx, base(config)+path, []gateway.Header{
		{Name: "Authorization", Value: "Bearer " + sig},
		{Name: "MerchantId", Value: merchant},
	}, raw, readOnly)
	if err != nil {
		return nil, nil, err
	}
	return http, response, nil
}

// Gateway is the OPay driver.
type Gateway struct{ gateway.Base }

// New is the `opay` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "opay"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"secret_key"},
		Options:  []string{"public_key", "merchant_id", "base_url", "refund_path", "country"},
		Required: []string{"secret_key", "public_key", "merchant_id"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpWebhook},
		Methods:                []string{"card", "wallet", "kiosk", "bnpl", "bank_installments"},
		SignatureCoversOutcome: true,
		PartialRefunds:         true,
		Currencies:             gateway.NewCurrencyFacts(),
	}
}

// Checkout creates a cashier order and redirects to its page.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	publicKey, err := config.Require("public_key")
	if err != nil {
		return nil, err
	}
	merchant, err := config.Require("merchant_id")
	if err != nil {
		return nil, err
	}
	if request.ReturnURL == nil {
		return nil, gateway.ErrInvalidRequest("OPay needs a return URL")
	}
	returnURL := *request.ReturnURL
	if request.WebhookURL == nil {
		return nil, gateway.ErrInvalidRequest("OPay needs a callback (webhook) URL")
	}
	webhookURL := *request.WebhookURL
	items := request.ItemsOrTotal()
	name := request.Reference
	if request.Description != nil {
		name = *request.Description
	} else if len(items) > 0 {
		name = items[0].Name
	}
	cancelURL := returnURL
	if v, ok := request.OptionString("cancel_url"); ok {
		cancelURL = v
	}
	expireAt := uint64(30)
	if request.ExpiresIn != nil {
		expireAt = max((*request.ExpiresIn+59)/60, 1)
	}
	products := make([]any, 0, len(items))
	for _, item := range items {
		description := item.Name
		if item.Description != nil {
			description = *item.Description
		}
		products = append(products, map[string]any{
			"productId":   item.ID,
			"name":        item.Name,
			"description": description,
			"price":       item.UnitPrice.Minor,
			"quantity":    item.Quantity,
		})
	}
	userID := ""
	if request.Customer.ID != nil {
		userID = *request.Customer.ID
	}
	body := map[string]any{
		"country":     country(config),
		"reference":   request.Reference,
		"amount":      map[string]any{"total": request.Amount.Minor, "currency": request.Amount.Currency.Code()},
		"returnUrl":   returnURL,
		"callbackUrl": webhookURL,
		"cancelUrl":   cancelURL,
		"expireAt":    expireAt,
		"product":     map[string]any{"name": name, "description": request.DescriptionOr(name)},
		"productList": products,
		"userInfo": map[string]any{
			"userEmail":  request.Customer.Email,
			"userId":     userID,
			"userMobile": request.Customer.Phone,
			"userName":   request.Customer.FullName(),
		},
	}
	if method, ok := request.PrimaryMethod(); ok {
		if pm, ok := payMethod(method); ok {
			body["payMethod"] = pm
		}
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/api/v1/international/cashier/create", []gateway.Header{
		{Name: "Authorization", Value: "Bearer " + publicKey},
		{Name: "MerchantId", Value: merchant},
	}, body)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	url, ok := gateway.Text(response.Body, "/data/cashierUrl")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the cashier response has no cashierUrl")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: text(response.Body, "/data/orderNo"),
		Status:            gateway.StatusPending,
		Action:            gateway.Redirect(url),
		Amount:            request.Amount,
		RawRequest:        http.Redact(gateway.ToValue(body)),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire reads the cashier order's status.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	body := map[string]any{"country": country(config), "reference": payment.Reference}
	http, response, err := signedPost(ctx, config, "/api/v1/international/cashier/status", body, true)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	data, _ := gateway.Pointer(response.Body, "/data")
	rawStatus, ok := gateway.Text(data, "/status")
	if !ok {
		rawStatus = "UNKNOWN"
	}
	inquiry := gateway.NewInquiry(StatusOf(rawStatus), rawStatus)
	inquiry.Reference = text(data, "/reference")
	if inquiry.Reference == nil {
		inquiry.Reference = &payment.Reference
	}
	inquiry.ProviderReference = text(data, "/orderNo")
	inquiry.TransactionID = text(data, "/orderNo")
	if amount, ok := gateway.Pointer(data, "/amount"); ok {
		inquiry.Amount = amountOf(amount)
	}
	inquiry.Raw = http.Redact(response.Body)
	return inquiry, nil
}

// Refund refunds part or all of a payment.
func (*Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	body := map[string]any{
		"country":           country(config),
		"reference":         request.RefundReference,
		"originalReference": payment.Reference,
		// The documented request has one amount, the refund's: OPay answers with it as
		// `refundAmount`.
		"amount": map[string]any{"total": request.Amount.Minor, "currency": request.Amount.Currency.Code()},
	}
	if request.Reason != nil {
		body["refundReason"] = *request.Reason
	}
	path := config.GetOr("refund_path", "/api/v1/international/payment/refund/create")
	http, response, err := signedPost(ctx, config, path, body, false)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	orderStatus, _ := gateway.Text(response.Body, "/data/orderStatus")
	status := gateway.OperationPending
	switch strings.ToUpper(orderStatus) {
	case "SUCCESS":
		status = gateway.OperationSucceeded
	case "FAIL", "FAILED", "CLOSE":
		status = gateway.OperationFailed
	}
	return &gateway.OperationResult{Status: status, ProviderID: text(response.Body, "/data/orderNo"),
		Amount: request.Amount, Raw: http.Redact(response.Body)}, nil
}

// ParseWebhook verifies a callback's `sha512` and normalises it.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	secret, err := config.Secret("secret_key")
	if err != nil {
		return nil, err
	}
	body, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	received, ok := gateway.Text(body, "/sha512")
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	payload, ok := gateway.Pointer(body, "/payload")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the callback has no `payload`")
	}
	expected := signature.HMACSHA3512Hex([]byte(secret), []byte(CallbackString(payload)))
	if !signature.HexEq(expected, received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	rawStatus, _ := gateway.Text(payload, "/status")
	// `refunded` is documented as a string ("true"/"false"); accept the boolean too, exactly as
	// CallbackString signs it.
	refunded := refundedFlag(payload)
	status := StatusOf(rawStatus)
	if refunded && strings.EqualFold(rawStatus, "SUCCESS") {
		status = gateway.StatusRefunded
	}
	transaction, _ := gateway.Text(payload, "/transactionId")
	suffix := "pay"
	if refunded {
		suffix = "refund"
	}
	event := gateway.NewWebhookEvent(config.Name, status, rawStatus, transaction+":"+rawStatus+":"+suffix)
	if refunded {
		event.Kind = gateway.WebhookRefund
	}
	event.Reference = text(payload, "/reference")
	event.TransactionID = gateway.StrPtr(transaction)
	currency := gateway.EGP
	if code, ok := gateway.Text(payload, "/currency"); ok {
		if c, err := gateway.ParseCurrency(code); err == nil {
			currency = c
		}
	}
	if amount, ok := gateway.Text(payload, "/amount"); ok {
		if minor, err := strconv.ParseInt(amount, 10, 64); err == nil {
			m := gateway.NewMoney(minor, currency)
			event.Amount = &m
		}
	}
	if instrument, ok := gateway.Text(payload, "/instrumentType"); ok {
		m := methodOf(instrument)
		event.Method = &m
	}
	event.Raw = gateway.RedactedValue(body, config.SecretValues())
	return event, nil
}
