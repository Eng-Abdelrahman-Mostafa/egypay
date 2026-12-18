// Package paytabs is the PayTabs driver (Egypt region): the hosted payment page, transaction
// query, refund, void and capture through follow-up transactions, signed IPNs and signed
// returns.
//
// Credentials: `server_key`. Options: `profile_id`, `base_url`
// (`https://secure-egypt.paytabs.com`; other regions have their own hosts).
//
// PayTabs has no separate sandbox host: test profiles are created in the merchant dashboard.
package paytabs

import (
	"context"
	"encoding/json"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

// SignatureHeader is the IPN signature header.
const SignatureHeader = "signature"

const host = "https://secure-egypt.paytabs.com"

func base(config *gateway.DriverConfig) string { return config.BaseURL(host, host) }

// ReturnString is the string a return POST is signed over: every non-empty field but
// `signature`, sorted by key, encoded like PHP's `http_build_query`.
func ReturnString(fields map[string]string) string {
	var parts []string
	for _, key := range gateway.SortedKeys(fields) {
		value := fields[key]
		if key == "signature" || value == "" {
			continue
		}
		parts = append(parts, signature.PHPURLEncode(key)+"="+signature.PHPURLEncode(value))
	}
	return strings.Join(parts, "&")
}

// StatusOf normalises a `payment_result.response_status` for a transaction type.
func StatusOf(responseStatus, tranType string) gateway.Status {
	kind := strings.ToLower(tranType)
	switch strings.ToUpper(responseStatus) {
	case "A":
		switch kind {
		case "refund":
			return gateway.StatusRefunded
		case "void", "release":
			return gateway.StatusVoided
		case "auth":
			return gateway.StatusAuthorized
		case "register":
			// A `register` only saves the card: PayTabs' SDK says never to treat it as a
			// payment.
			return gateway.StatusPending
		}
		return gateway.StatusPaid
	case "H", "P":
		return gateway.StatusPending
	case "V":
		return gateway.StatusVoided
	case "X":
		return gateway.StatusExpired
	case "C":
		return gateway.StatusCancelled
	}
	return gateway.StatusFailed
}

func text(value any, ptr string) *string {
	if t, ok := gateway.Text(value, ptr); ok {
		return &t
	}
	return nil
}

func textOr(value any, ptr, fallback string) string {
	if t, ok := gateway.Text(value, ptr); ok {
		return t
	}
	return fallback
}

func methodOf(info any) *gateway.Method {
	raw, ok := gateway.FirstText(info, "/payment_method", "/card_scheme")
	if !ok {
		return nil
	}
	method := strings.ToLower(raw)
	var m gateway.Method
	switch {
	case strings.Contains(method, "meeza"):
		m = gateway.Simple(gateway.MethodMeeza)
	case strings.Contains(method, "valu"):
		m = gateway.Valu
	case strings.Contains(method, "aman"):
		m = gateway.Aman
	case strings.Contains(method, "apple"):
		m = gateway.Simple(gateway.MethodApplePay)
	case strings.Contains(method, "wallet"):
		m = gateway.Wallet("any")
	case containsAny(method, "visa", "mastercard", "card", "mada", "amex"):
		m = gateway.Card
	default:
		m = gateway.OtherMethod(method)
	}
	return &m
}

func containsAny(s string, parts ...string) bool {
	for _, p := range parts {
		if strings.Contains(s, p) {
			return true
		}
	}
	return false
}

func paymentMethods(methods []gateway.Method) []string {
	var out []string
	for _, method := range methods {
		switch method.Type {
		case gateway.MethodCard:
			out = append(out, "creditcard")
		case gateway.MethodMeeza:
			out = append(out, "meezaqr")
		case gateway.MethodBnpl:
			out = append(out, "valu")
		case gateway.MethodKiosk:
			out = append(out, "aman")
		case gateway.MethodApplePay:
			out = append(out, "applepay")
		case gateway.MethodOther:
			out = append(out, method.Value)
		}
	}
	return out
}

func field(body any, key string) (any, bool) {
	m, ok := body.(map[string]any)
	if !ok {
		return nil, false
	}
	v, ok := m[key]
	return v, ok
}

func moneyOf(body any) *gateway.Money {
	currency := gateway.EGP
	if code, ok := gateway.FirstText(body, "/cart_currency", "/tran_currency"); ok {
		if c, err := gateway.ParseCurrency(code); err == nil {
			currency = c
		}
	}
	value, ok := field(body, "cart_amount")
	if !ok {
		if value, ok = field(body, "tran_total"); !ok {
			return nil
		}
	}
	m, err := gateway.MoneyFromJSONMajor(value, currency)
	if err != nil {
		return nil
	}
	return &m
}

func errorFields(body any) (string, string) {
	code, _ := gateway.FirstText(body, "/code", "/payment_result/response_code")
	message, _ := gateway.FirstText(body, "/message", "/payment_result/response_message")
	return code, message
}

func auth(config *gateway.DriverConfig) ([]gateway.Header, error) {
	key, err := config.Secret("server_key")
	if err != nil {
		return nil, err
	}
	return []gateway.Header{{Name: "Authorization", Value: key}}, nil
}

func profile(config *gateway.DriverConfig) (any, error) {
	id, err := config.Require("profile_id")
	if err != nil {
		return nil, err
	}
	if n, err := strconv.ParseInt(id, 10, 64); err == nil {
		return json.Number(strconv.FormatInt(n, 10)), nil
	}
	return id, nil
}

// Gateway is the PayTabs driver.
type Gateway struct{ gateway.Base }

// New is the `paytabs` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "paytabs"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"server_key"},
		Options:  []string{"profile_id", "base_url"},
		Required: []string{"server_key", "profile_id"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpVoid, gateway.OpCapture, gateway.OpWebhook, gateway.OpReturn},
		Methods:                []string{"card", "meeza", "bnpl", "kiosk", "apple_pay"},
		SignatureCoversOutcome: true,
		PartialRefunds:         true,
		Currencies:             gateway.CurrencyFacts{},
	}
}

func optOr(value *string, fallback string) string {
	if value == nil {
		return fallback
	}
	return *value
}

// Checkout creates a payment page request and redirects to it.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	headers, err := auth(config)
	if err != nil {
		return nil, err
	}
	profileID, err := profile(config)
	if err != nil {
		return nil, err
	}
	tranType := "sale"
	if v, ok := request.OptionString("capture"); ok && v == "manual" {
		tranType = "auth"
	}
	customer := request.Customer
	body := map[string]any{
		"profile_id":       profileID,
		"tran_type":        tranType,
		"tran_class":       "ecom",
		"cart_id":          request.Reference,
		"cart_description": request.DescriptionOr(request.Reference),
		"cart_currency":    request.Amount.Currency.Code(),
		"cart_amount":      json.Number(gateway.NumberText(json.Number(request.Amount.Decimal()))),
		"paypage_lang":     string(request.Language),
		"hide_shipping":    true,
		"customer_details": map[string]any{
			"name":    customer.FullName(),
			"email":   customer.Email,
			"phone":   customer.Phone,
			"street1": optOr(customer.Street, "NA"),
			"city":    optOr(customer.City, "Cairo"),
			"state":   "C",
			"country": optOr(customer.Country, "EG"),
		},
	}
	if request.WebhookURL != nil {
		body["callback"] = *request.WebhookURL
	}
	if request.ReturnURL != nil {
		body["return"] = *request.ReturnURL
	}
	if methods := paymentMethods(request.Methods); len(methods) > 0 {
		body["payment_methods"] = methods
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/payment/request", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	url, ok := gateway.Text(response.Body, "/redirect_url")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the response has no redirect_url")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: text(response.Body, "/tran_ref"),
		Status:            gateway.StatusPending,
		Action:            gateway.Redirect(url),
		Amount:            request.Amount,
		RawRequest:        http.Redact(body),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire queries the transaction (by tran_ref, or the latest one of the cart).
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	profileID, err := profile(config)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"profile_id": profileID}
	if payment.ProviderReference != nil {
		body["tran_ref"] = *payment.ProviderReference
	} else {
		body["cart_id"] = payment.Reference
	}
	headers, err := auth(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSONReadOnly(ctx, base(config)+"/payment/query", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	// A cart_id query answers with a list; take the latest transaction.
	transaction := response.Body
	if list, ok := transaction.([]any); ok {
		transaction = nil
		if len(list) > 0 {
			transaction = list[len(list)-1]
		}
	}
	responseStatus := textOr(transaction, "/payment_result/response_status", "")
	tranType := textOr(transaction, "/tran_type", "sale")
	status := gateway.StatusPending
	if responseStatus != "" {
		status = StatusOf(responseStatus, tranType)
	}
	inquiry := gateway.NewInquiry(status, tranType+":"+responseStatus)
	inquiry.Reference = text(transaction, "/cart_id")
	if inquiry.Reference == nil {
		inquiry.Reference = &payment.Reference
	}
	inquiry.ProviderReference = text(transaction, "/tran_ref")
	inquiry.TransactionID = text(transaction, "/tran_ref")
	inquiry.Amount = moneyOf(transaction)
	if info, ok := field(transaction, "payment_info"); ok {
		inquiry.Method = methodOf(info)
	}
	inquiry.Raw = http.Redact(response.Body)
	return inquiry, nil
}

// Refund refunds through a follow-up `refund` transaction.
func (*Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	return followUp(ctx, config, payment, "refund", request.Amount, request.Reason, request.RefundReference)
}

// Void voids through a follow-up `void` transaction.
func (*Gateway) Void(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	return followUp(ctx, config, payment, "void", payment.Amount, nil, payment.Reference)
}

// Capture captures through a follow-up `capture` transaction.
func (*Gateway) Capture(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, amount gateway.Money) (*gateway.OperationResult, error) {
	return followUp(ctx, config, payment, "capture", amount, nil, payment.Reference)
}

// ParseWebhook verifies an IPN (HMAC-SHA256 of the raw body with the server key) and
// normalises it.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	key, err := config.Secret("server_key")
	if err != nil {
		return nil, err
	}
	received, ok := request.Header(SignatureHeader)
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	if !signature.HexEq(signature.HMACSHA256Hex([]byte(key), request.Body), received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	body, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	// PayTabs' SDK checks that the IPN belongs to the configured profile before trusting it.
	if expected, ok := config.Get("profile_id"); ok {
		if got, ok := gateway.Text(body, "/profile_id"); ok && strings.TrimSpace(expected) != strings.TrimSpace(got) {
			return nil, gateway.ErrInvalidSignature(config.Name)
		}
	}
	responseStatus := textOr(body, "/payment_result/response_status", "")
	tranType := textOr(body, "/tran_type", "sale")
	status := StatusOf(responseStatus, tranType)
	tranRef := textOr(body, "/tran_ref", "")
	succeeded := strings.EqualFold(responseStatus, "A")
	kind := gateway.WebhookPayment
	// A declined refund or void says nothing new about the payment.
	switch strings.ToLower(tranType) {
	case "refund":
		kind = gateway.WebhookRefund
		if !succeeded {
			status = gateway.StatusPaid
		}
	case "void", "release":
		kind = gateway.WebhookVoid
		if !succeeded {
			status = gateway.StatusPaid
		}
	}
	event := gateway.NewWebhookEvent(config.Name, status, tranType+":"+responseStatus, tranRef+":"+responseStatus)
	event.Kind = kind
	event.Reference = text(body, "/cart_id")
	if previous := text(body, "/previous_tran_ref"); previous != nil && kind != gateway.WebhookPayment {
		event.ProviderReference = previous
	} else {
		ref := tranRef
		event.ProviderReference = &ref
	}
	event.TransactionID = gateway.StrPtr(tranRef)
	event.Amount = moneyOf(body)
	if info, ok := field(body, "payment_info"); ok {
		event.Method = methodOf(info)
	}
	event.Raw = gateway.RedactedValue(body, config.SecretValues())
	return event, nil
}

// VerifyReturn verifies a signed return POST.
func (*Gateway) VerifyReturn(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	key, err := config.Secret("server_key")
	if err != nil {
		return nil, err
	}
	fields := request.Fields()
	received, ok := fields["signature"]
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	if !signature.HexEq(signature.HMACSHA256Hex([]byte(key), []byte(ReturnString(fields))), received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	out := &gateway.ReturnOutcome{Verified: true}
	if v, ok := fields["cartId"]; ok {
		out.Reference = &v
	}
	if v, ok := fields["tranRef"]; ok {
		out.ProviderReference = &v
	}
	return out, nil
}

func followUp(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, tranType string, amount gateway.Money, reason *string, cartID string) (*gateway.OperationResult, error) {
	var tranRef string
	switch {
	case payment.TransactionID != nil:
		tranRef = *payment.TransactionID
	case payment.ProviderReference != nil:
		tranRef = *payment.ProviderReference
	default:
		return nil, gateway.ErrInvalidRequest("a PayTabs %s needs the original tran_ref", tranType)
	}
	profileID, err := profile(config)
	if err != nil {
		return nil, err
	}
	description := tranType
	if reason != nil {
		description = *reason
	}
	body := map[string]any{
		"profile_id":       profileID,
		"tran_type":        tranType,
		"tran_class":       "ecom",
		"cart_id":          cartID,
		"cart_currency":    amount.Currency.Code(),
		"cart_amount":      json.Number(gateway.NumberText(json.Number(amount.Decimal()))),
		"cart_description": description,
		"tran_ref":         tranRef,
	}
	headers, err := auth(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/payment/request", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	status := gateway.OperationFailed
	switch textOr(response.Body, "/payment_result/response_status", "") {
	case "A":
		status = gateway.OperationSucceeded
	case "H", "P":
		status = gateway.OperationPending
	}
	return &gateway.OperationResult{
		Status:     status,
		ProviderID: text(response.Body, "/tran_ref"),
		Amount:     amount,
		Raw:        http.Redact(response.Body),
	}, nil
}
