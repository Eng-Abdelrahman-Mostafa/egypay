// Package myfatoorah is the MyFatoorah driver: the hosted payment page (`POST /v3/payments`),
// invoice inquiry (`GET /v3/invoices/…`), refunds (`POST /v3/refunds`), the methods and service
// charges `InitiatePayment` lists for an amount (fed into the payment picker), and version 2
// webhooks signed with `MyFatoorah-Signature`.
//
// Credentials: `api_key` (the `Authorization: Bearer` token) and `webhook_secret` (the secret
// the webhook v2 signature is keyed with). Options: `country` (the live host: `EGY` (default)
// `api-eg.myfatoorah.com`; `KWT`, `BHR`, `OMN`, `JOR` `api.myfatoorah.com`; `SAU` `api-sa…`;
// `ARE` `api-ae…`; `QAT` `api-qa…`; every country tests on `apitest.myfatoorah.com`) and
// `base_url`.
//
// The webhook signature covers the invoice id, the invoice and transaction statuses and the
// payment id, but not the amount, so the capabilities' SignatureCoversOutcome is false: a
// verified webhook only says which invoice to ask about, and the payment settles from the
// invoice inquiry. The browser return carries an unsigned `paymentId`; the return URL also
// carries the reference, which only triggers that inquiry.
//
// A refund is a request MyFatoorah's finance team reviews: it starts pending.
package myfatoorah

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"math"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

// SignatureHeader is the webhook signature header.
const SignatureHeader = "myfatoorah-signature"

// VersionHeader is the webhook version header (only `v2` is accepted).
const VersionHeader = "myfatoorah-webhook-version"

// TestHost is the test host every country shares.
const TestHost = "https://apitest.myfatoorah.com"

// LiveHost is the live API host for a country (ISO 3166 alpha-3), as MyFatoorah's library
// configures it (config error for a country MyFatoorah doesn't serve).
func LiveHost(country string) (string, error) {
	switch upper := strings.ToUpper(country); upper {
	case "EGY":
		return "https://api-eg.myfatoorah.com", nil
	case "KWT", "BHR", "OMN", "JOR":
		return "https://api.myfatoorah.com", nil
	case "SAU":
		return "https://api-sa.myfatoorah.com", nil
	case "ARE":
		return "https://api-ae.myfatoorah.com", nil
	case "QAT":
		return "https://api-qa.myfatoorah.com", nil
	default:
		return "", gateway.ErrConfig("MyFatoorah has no API host for country `%s` (EGY, KWT, BHR, OMN, JOR, SAU, ARE, QAT)", upper)
	}
}

func base(config *gateway.DriverConfig) (string, error) {
	if url, ok := config.Get("base_url"); ok {
		return strings.TrimRight(url, "/"), nil
	}
	if !config.Mode.IsLive() {
		return TestHost, nil
	}
	return LiveHost(config.GetOr("country", "EGY"))
}

// phpText is a JSON value as PHP's sprintf('%s', …) writes it into the signed string (the way
// MyFatoorah's library builds it): null and false are empty, true is 1, whole floats have no
// fraction.
func phpText(value any) string {
	switch v := value.(type) {
	case nil:
		return ""
	case bool:
		if v {
			return "1"
		}
		return ""
	case string:
		return v
	case json.Number:
		text := v.String()
		if _, err := strconv.ParseInt(text, 10, 64); err == nil {
			return text
		}
		if _, err := strconv.ParseUint(text, 10, 64); err == nil {
			return text
		}
		if f, err := strconv.ParseFloat(text, 64); err == nil && f == math.Trunc(f) && math.Abs(f) < 1e15 {
			return strconv.FormatInt(int64(f), 10)
		}
		return gateway.NumberText(v)
	}
	return string(gateway.MustJSON(value))
}

// signedFields are the signed fields of a version 2 webhook, in MyFatoorah's order, per event
// code.
func signedFields(code int64) ([]string, bool) {
	switch code {
	case 1:
		return []string{"Invoice.Id", "Invoice.Status", "Transaction.Status", "Transaction.PaymentId",
			"Invoice.ExternalIdentifier"}, true
	case 2:
		return []string{"Refund.Id", "Refund.Status", "Amount.ValueInBaseCurrency", "ReferencedInvoice.Id"}, true
	case 3:
		return []string{"Deposit.Reference", "Deposit.ValueInBaseCurrency", "Deposit.NumberOfTransactions"}, true
	case 4:
		return []string{"Supplier.Code", "KycDecision.Status"}, true
	case 5:
		return []string{"Recurring.Id", "Recurring.Status", "Recurring.InitialInvoiceId"}, true
	}
	return nil, false
}

// get is an object's member (absent for a non-object).
func get(value any, key string) (any, bool) {
	m, ok := value.(map[string]any)
	if !ok {
		return nil, false
	}
	v, ok := m[key]
	return v, ok
}

func field(data any, path string) (any, bool) {
	current := data
	for _, key := range strings.Split(path, ".") {
		next, ok := get(current, key)
		if !ok {
			return nil, false
		}
		current = next
	}
	return current, true
}

// WebhookSignatureString is the string a version 2 webhook is signed over: the event's fields
// in MyFatoorah's order, `Name=value` joined with `,` (a missing or null value is empty). ok is
// false for an event code MyFatoorah doesn't document.
func WebhookSignatureString(code int64, data any) (string, bool) {
	fields, ok := signedFields(code)
	if !ok {
		return "", false
	}
	parts := make([]string, len(fields))
	for i, name := range fields {
		value := ""
		if v, ok := field(data, name); ok {
			value = phpText(v)
		}
		parts[i] = name + "=" + value
	}
	return strings.Join(parts, ","), true
}

// WebhookSignature is the `MyFatoorah-Signature` of a version 2 webhook:
// base64(HMAC_SHA256(secret, string)).
func WebhookSignature(secret string, code int64, data any) (string, bool) {
	message, ok := WebhookSignatureString(code, data)
	if !ok {
		return "", false
	}
	return signature.HMACSHA256Base64([]byte(secret), []byte(message)), true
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

func errorFields(body any) (string, string) {
	errs, ok := get(body, "ValidationErrors")
	if !ok {
		errs, _ = get(body, "FieldsErrors")
	}
	message := ""
	if list, ok := errs.([]any); ok {
		parts := make([]string, len(list))
		for i, e := range list {
			parts[i] = textOr(e, "/Name") + ": " + textOr(e, "/Error")
		}
		message = strings.Join(parts, "; ")
	}
	if message == "" {
		message, _ = gateway.FirstText(body, "/Data/ErrorMessage", "/Message")
	}
	code, _ := gateway.FirstText(body, "/Data/ErrorCode", "/ErrorCode")
	return code, message
}

// ensureOK is the response if it is 2xx and `IsSuccess` isn't false (MyFatoorah's own success
// test).
func ensureOK(http *gateway.HTTP, response *gateway.ProviderResponse) (*gateway.ProviderResponse, error) {
	response, err := http.Ensure(response, errorFields)
	if err != nil {
		return nil, err
	}
	refused := false
	if v, ok := get(response.Body, "IsSuccess"); ok {
		switch t := v.(type) {
		case bool:
			refused = !t
		case string:
			refused = !strings.EqualFold(t, "true")
		}
	}
	if refused {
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

func number(m gateway.Money) json.Number {
	return json.Number(gateway.NumberText(json.Number(m.Decimal())))
}

// v3Method is the `PaymentMethod` value `POST /v3/payments` takes for a method; ok is false to
// show every method the account has enabled.
func v3Method(method gateway.Method) (string, bool) {
	switch method.Type {
	case gateway.MethodCard:
		return "CARD", true
	case gateway.MethodApplePay:
		return "APPLE_PAY", true
	case gateway.MethodOther:
		return strings.ToUpper(method.Value), true
	}
	return "", false
}

// methodOfCode is the method an `InitiatePayment` code selects, when `POST /v3/payments` can
// target it.
func methodOfCode(code string) (gateway.Method, bool) {
	switch strings.ToLower(code) {
	case "vm":
		return gateway.Card, true
	case "ap":
		return gateway.Simple(gateway.MethodApplePay), true
	case "gp":
		return gateway.OtherMethod("GOOGLE_PAY"), true
	case "kn":
		return gateway.OtherMethod("KNET"), true
	}
	return gateway.Method{}, false
}

func methodOfName(name string) gateway.Method {
	upper := strings.NewReplacer(" ", "", "_", "").Replace(strings.ToUpper(name))
	switch {
	case strings.Contains(upper, "VISA") || strings.Contains(upper, "MASTER") || upper == "CARD":
		return gateway.Card
	case strings.Contains(upper, "APPLEPAY"):
		return gateway.Simple(gateway.MethodApplePay)
	}
	return gateway.OtherMethod(strings.ToLower(name))
}

func withReference(url, reference string) string {
	separator := "?"
	if strings.Contains(url, "?") {
		separator = "&"
	}
	return url + separator + "reference=" + reference
}

// InvoiceInquiry is the inquiry an invoice (`GET /v3/invoices/…`) answers, after checking it is
// this payment's (decode error when the invoice is another payment's or has no status).
func InvoiceInquiry(driver string, body any, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	data, _ := get(body, "Data")
	invoice, _ := get(data, "Invoice")
	id, ok := gateway.Text(invoice, "/Id")
	if !ok {
		return nil, gateway.ErrDecode(driver, "the invoice has no Id")
	}
	// The answer must be about this payment: the stored invoice id, and the reference sent as
	// the external identifier.
	if payment.ProviderReference != nil && *payment.ProviderReference != id {
		return nil, gateway.ErrDecode(driver, fmt.Sprintf("asked for invoice Some(%q), MyFatoorah answered %s", *payment.ProviderReference, id))
	}
	if external, ok := gateway.Text(invoice, "/ExternalIdentifier"); ok && external != payment.Reference {
		return nil, gateway.ErrDecode(driver, fmt.Sprintf("the invoice belongs to `%s`, not `%s`", external, payment.Reference))
	}
	rawStatus, ok := gateway.Text(invoice, "/Status")
	if !ok {
		return nil, gateway.ErrDecode(driver, "the invoice has no Status")
	}
	rawStatus = strings.ToUpper(rawStatus)
	list, _ := get(data, "Transactions")
	transactions, _ := list.([]any)
	withStatus := func(wanted string) any {
		for _, t := range transactions {
			if s, ok := gateway.Text(t, "/Status"); ok && strings.EqualFold(s, wanted) {
				return t
			}
		}
		return nil
	}
	success := withStatus("SUCCESS")
	authorized := withStatus("AUTHORIZE")
	var last any
	if len(transactions) > 0 {
		last = transactions[len(transactions)-1]
	}
	lastFailed := false
	if s, ok := gateway.Text(last, "/Status"); ok && strings.EqualFold(s, "FAILED") {
		lastFailed = true
	}
	// Paid only with a successful transaction, as MyFatoorah's own library decides.
	var status gateway.Status
	var transaction any
	switch {
	case rawStatus == "PAID" && success != nil:
		status, transaction = gateway.StatusPaid, success
	case authorized != nil && rawStatus != "CANCELED":
		status, transaction = gateway.StatusAuthorized, authorized
	case rawStatus == "CANCELED" || rawStatus == "CANCELLED" || rawStatus == "EXPIRED":
		status, transaction = gateway.StatusExpired, last
	case lastFailed:
		status, transaction = gateway.StatusFailed, last
	default:
		status, transaction = gateway.StatusPending, last
	}
	inquiry := gateway.NewInquiry(status, rawStatus)
	inquiry.Reference = &payment.Reference
	inquiry.ProviderReference = &id
	inquiry.TransactionID = text(transaction, "/PaymentId")
	if name, ok := gateway.Text(transaction, "/PaymentMethod"); ok {
		m := methodOfName(name)
		inquiry.Method = &m
	}
	amount, _ := get(data, "Amount")
	money := func(value, currencyPtr string) *gateway.Money {
		code, ok := gateway.Text(amount, currencyPtr)
		if !ok {
			return nil
		}
		currency, err := gateway.ParseCurrency(code)
		if err != nil {
			return nil
		}
		v, ok := get(amount, value)
		if !ok {
			return nil
		}
		m, err := gateway.MoneyFromJSONMajor(v, currency)
		if err != nil {
			return nil
		}
		return &m
	}
	// The order was created in the payment's currency (`DisplayCurrency`); the base currency
	// only answers when it is the same one.
	if m := money("ValueInDisplayCurrency", "/DisplayCurrency"); m != nil && m.Currency == payment.Amount.Currency {
		inquiry.Amount = m
	} else {
		inquiry.Amount = money("ValueInBaseCurrency", "/BaseCurrency")
	}
	inquiry.Raw = gateway.RedactedValue(body, nil)
	return inquiry, nil
}

// RefundedTotal is the refunded total a `GetRefundStatus` answer reports: refunds in the
// `Refunded` state, in the account's base currency (nil when there is none or it can't be
// read).
func RefundedTotal(body any) *gateway.Money {
	value, _ := gateway.Pointer(body, "/Data/RefundStatusResult")
	results, ok := value.([]any)
	if !ok {
		return nil
	}
	var total *gateway.Money
	for _, refund := range results {
		if s, ok := gateway.Text(refund, "/RefundStatus"); !ok || !strings.EqualFold(s, "Refunded") {
			continue
		}
		code, ok := gateway.Text(refund, "/BaseCurrency")
		if !ok {
			return nil
		}
		currency, err := gateway.ParseCurrency(code)
		if err != nil {
			return nil
		}
		v, ok := get(refund, "RefundAmount")
		if !ok {
			if v, ok = get(refund, "Amount"); !ok {
				return nil
			}
		}
		m, err := gateway.MoneyFromJSONMajor(v, currency)
		if err != nil {
			return nil
		}
		switch {
		case total == nil:
			total = &m
		case total.Currency == m.Currency:
			sum := gateway.NewMoney(saturatingAdd(total.Minor, m.Minor), total.Currency)
			total = &sum
		default:
			return nil
		}
	}
	return total
}

func saturatingAdd(a, b int64) int64 {
	sum := a + b
	if b > 0 && sum < a {
		return math.MaxInt64
	}
	if b < 0 && sum > a {
		return math.MinInt64
	}
	return sum
}

// ListedMethods are the methods an `InitiatePayment` answer lists, with their service charges.
func ListedMethods(body any, amount gateway.Money) []gateway.ProviderMethod {
	value, _ := gateway.Pointer(body, "/Data/PaymentMethods")
	methods, _ := value.([]any)
	listed := []gateway.ProviderMethod{}
	for _, entry := range methods {
		code, ok := gateway.Text(entry, "/PaymentMethodCode")
		if !ok {
			continue
		}
		method, ok := methodOfCode(code)
		if !ok {
			continue
		}
		known := false
		for _, l := range listed {
			if l.Method == method {
				known = true
				break
			}
		}
		if known {
			continue
		}
		currency := amount.Currency
		if iso, ok := gateway.Text(entry, "/CurrencyIso"); ok {
			if c, err := gateway.ParseCurrency(iso); err == nil {
				currency = c
			}
		}
		charge := gateway.NewMoney(0, currency)
		if v, ok := get(entry, "ServiceCharge"); ok {
			if m, err := gateway.MoneyFromJSONMajor(v, currency); err == nil {
				charge = m
			}
		}
		total := gateway.NewMoney(saturatingAdd(amount.Minor, charge.Minor), currency)
		if v, ok := get(entry, "TotalAmount"); ok {
			if m, err := gateway.MoneyFromJSONMajor(v, currency); err == nil {
				total = m
			}
		}
		label, _ := gateway.FirstText(entry, "/PaymentMethodEn", "/PaymentMethodAr")
		listed = append(listed, gateway.ProviderMethod{
			Method:        method,
			Code:          code,
			Label:         label,
			ServiceCharge: charge,
			Total:         total,
			ImageURL:      text(entry, "/ImageUrl"),
		})
	}
	return listed
}

// Gateway is the MyFatoorah driver.
type Gateway struct{ gateway.Base }

// New is the `myfatoorah` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "myfatoorah"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"api_key", "webhook_secret"},
		Options:  []string{"country", "base_url"},
		Required: []string{"api_key", "webhook_secret"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpWebhook},
		Methods:        []string{"card", "apple_pay"},
		PartialRefunds: true,
		Currencies:     gateway.CurrencyFacts{},
	}
}

// Checkout creates a payment and redirects to its page.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	headers, err := bearer(config)
	if err != nil {
		return nil, err
	}
	customer := request.Customer
	customerJSON := map[string]any{"Reference": request.Reference}
	if name := strings.TrimSpace(customer.FirstName + " " + customer.LastName); name != "" {
		customerJSON["Name"] = name
	}
	if customer.Email != "" {
		customerJSON["Email"] = customer.Email
	}
	urls := map[string]any{}
	if request.ReturnURL != nil {
		urls["Redirection"] = withReference(*request.ReturnURL, request.Reference)
	}
	if request.WebhookURL != nil {
		urls["Webhook"] = *request.WebhookURL
	}
	body := map[string]any{
		"Order": map[string]any{
			"Amount":             number(request.Amount),
			"Currency":           request.Amount.Currency.Code(),
			"ExternalIdentifier": request.Reference,
		},
		"Customer":        customerJSON,
		"IntegrationUrls": urls,
		"Language":        strings.ToUpper(string(request.Language)),
	}
	if primary, ok := request.PrimaryMethod(); ok {
		if method, ok := v3Method(primary); ok {
			body["PaymentMethod"] = method
		}
	}
	root, err := base(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, root+"/v3/payments", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	data, _ := get(response.Body, "Data")
	invoice, ok := gateway.Text(data, "/InvoiceId")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the payment has no InvoiceId")
	}
	url, ok := gateway.Text(data, "/PaymentURL")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the payment has no PaymentURL")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &invoice,
		// Even a payment MyFatoorah reports complete settles only from the inquiry.
		Status:      gateway.StatusPending,
		Action:      gateway.Redirect(url),
		Amount:      request.Amount,
		RawRequest:  http.Redact(body),
		RawResponse: http.Redact(response.Body),
	}, nil
}

// Inquire reads the invoice (by its id, or by the reference sent as its external identifier)
// and, for a paid or authorised one, the refunds made since.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	root, err := base(config)
	if err != nil {
		return nil, err
	}
	var url string
	if payment.ProviderReference != nil {
		url = root + "/v3/invoices/" + signature.RFC3986(*payment.ProviderReference)
	} else {
		// The create call's answer was lost: find the invoice by the reference sent as its
		// external identifier.
		url = root + "/v3/invoices/externalIdentifier/" + signature.RFC3986(payment.Reference)
	}
	headers, err := bearer(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.Get(ctx, url, headers, nil)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	inquiry, err := InvoiceInquiry(config.Name, response.Body, payment)
	if err != nil {
		return nil, err
	}
	if (inquiry.Status == gateway.StatusPaid || inquiry.Status == gateway.StatusAuthorized) && inquiry.ProviderReference != nil {
		// Refunds made since (by egypay or in the portal), as MyFatoorah reports them. A failed
		// lookup leaves the refunded amount unknown.
		refunded, err := refundStatus(ctx, config, *inquiry.ProviderReference)
		if err != nil {
			slog.WarnContext(ctx, "egypay myfatoorah refund status failed", "reference", payment.Reference, "error", err.Error())
		} else {
			inquiry.Refunded = refunded
		}
	}
	return inquiry, nil
}

func refundStatus(ctx context.Context, config *gateway.DriverConfig, invoice string) (*gateway.Money, error) {
	root, err := base(config)
	if err != nil {
		return nil, err
	}
	headers, err := bearer(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSONReadOnly(ctx, root+"/v2/GetRefundStatus", headers,
		map[string]any{"Key": invoice, "KeyType": "InvoiceId"})
	if err != nil {
		return nil, err
	}
	// An invoice with no refunds may answer with a refusal: that is no refund.
	response, err = ensureOK(http, response)
	if err != nil {
		return nil, nil
	}
	return RefundedTotal(response.Body), nil
}

// Refund requests a refund (reviewed by MyFatoorah: it starts pending).
func (*Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	paymentID, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	body := map[string]any{
		"PaymentId":          paymentID,
		"Amount":             number(request.Amount),
		"ExternalIdentifier": request.RefundReference,
	}
	if request.Reason != nil {
		body["Comment"] = *request.Reason
	}
	root, err := base(config)
	if err != nil {
		return nil, err
	}
	headers, err := bearer(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, root+"/v3/refunds", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	refund, _ := gateway.Pointer(response.Body, "/Data/Refund")
	// A refund is a request MyFatoorah reviews: it starts pending.
	status := gateway.OperationPending
	switch strings.ToUpper(textOr(refund, "/Status")) {
	case "REFUNDED":
		status = gateway.OperationSucceeded
	case "CANCELED", "CANCELLED", "REJECTED":
		status = gateway.OperationFailed
	}
	return &gateway.OperationResult{Status: status, ProviderID: text(refund, "/Id"),
		Amount: request.Amount, Raw: http.Redact(response.Body)}, nil
}

// ProviderMethods lists the methods `InitiatePayment` offers for amount, with their service
// charges.
func (*Gateway) ProviderMethods(ctx context.Context, config *gateway.DriverConfig, amount gateway.Money) ([]gateway.ProviderMethod, error) {
	http := gateway.NewHTTP(config)
	body := map[string]any{"InvoiceAmount": number(amount), "CurrencyIso": amount.Currency.Code()}
	root, err := base(config)
	if err != nil {
		return nil, err
	}
	headers, err := bearer(config)
	if err != nil {
		return nil, err
	}
	response, err := http.PostJSONReadOnly(ctx, root+"/v2/InitiatePayment", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = ensureOK(http, response); err != nil {
		return nil, err
	}
	return ListedMethods(response.Body, amount), nil
}

// ParseWebhook verifies a version 2 webhook and normalises it. Only the signed fields are
// read: the invoice id locates the payment and the inquiry settles it.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	received, ok := request.Header(SignatureHeader)
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	secret, err := config.Secret("webhook_secret")
	if err != nil {
		return nil, err
	}
	if version, ok := request.Header(VersionHeader); !ok || !strings.EqualFold(strings.TrimSpace(version), "v2") {
		// Version 1 signs a different string; this driver verifies version 2 only.
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	payload, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	codeValue, _ := gateway.Pointer(payload, "/Event/Code")
	var code int64
	switch v := codeValue.(type) {
	case json.Number:
		n, err := v.Int64()
		if err != nil {
			return nil, gateway.ErrMissingSignature(config.Name)
		}
		code = n
	case string:
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil {
			return nil, gateway.ErrMissingSignature(config.Name)
		}
		code = n
	default:
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	data, ok := get(payload, "Data")
	if _, isObject := data.(map[string]any); !ok || !isObject {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	expected, ok := WebhookSignature(secret, code, data)
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	if !signature.ExactEq(expected, received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	signed := func(path string) string {
		if v, ok := field(data, path); ok {
			return phpText(v)
		}
		return ""
	}
	var event *gateway.WebhookEvent
	switch code {
	case 1:
		rawStatus := strings.ToUpper(signed("Transaction.Status"))
		status := gateway.StatusPending
		switch rawStatus {
		case "SUCCESS":
			status = gateway.StatusPaid
		case "AUTHORIZE":
			status = gateway.StatusAuthorized
		case "FAILED":
			status = gateway.StatusFailed
		case "CANCELED", "CANCELLED":
			status = gateway.StatusExpired
		}
		invoice := signed("Invoice.Id")
		paymentID := signed("Transaction.PaymentId")
		event = gateway.NewWebhookEvent(config.Name, status, rawStatus, invoice+":"+paymentID+":"+rawStatus)
		// Only the signed invoice id locates the payment; the status is a hint the invoice
		// inquiry confirms.
		event.ProviderReference = gateway.StrPtr(invoice)
		event.TransactionID = gateway.StrPtr(paymentID)
	case 2:
		rawStatus := strings.ToUpper(signed("Refund.Status"))
		status := gateway.StatusPaid
		if rawStatus == "REFUNDED" {
			status = gateway.StatusRefunded
		}
		event = gateway.NewWebhookEvent(config.Name, status, "refund:"+rawStatus,
			"refund:"+signed("Refund.Id")+":"+rawStatus)
		event.Kind = gateway.WebhookRefund
		event.ProviderReference = gateway.StrPtr(signed("ReferencedInvoice.Id"))
	default:
		// Deposits, supplier KYC and recurring events are verified, then ignored: they locate
		// no payment.
		c := strconv.FormatInt(code, 10)
		event = gateway.NewWebhookEvent(config.Name, gateway.StatusPending, "event:"+c, "event:"+c+":"+expected)
	}
	event.Raw = gateway.RedactedValue(payload, config.SecretValues())
	return event, nil
}
