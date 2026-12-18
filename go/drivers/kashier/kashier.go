// Package kashier is the Kashier driver: payment sessions (hosted checkout), session inquiry,
// refund and void through the orders API, `x-kashier-signature` webhooks and signed redirects.
//
// Credentials: `secret_key` (the `Authorization` header), `api_key` (the "Payment API key":
// the `api-key` header and the key of every Kashier signature). Options: `merchant_id`,
// `base_url` (`https://api.kashier.io`), `fep_url` (`https://fep.kashier.io`).
//
// A refund or void targets Kashier's order id and, optionally, one of its transactions, so the
// transaction id this driver reports is `"{kashierOrderId}:{transactionId}"`, or just the order
// id when Kashier gives no transaction id (an inquiry); without one Kashier refunds the order's
// pay transaction.
//
// Saved cards: a checkout with `save_card` asks the payment session to save the card
// (`saveCard`, option `save_card_mode`: `forced` by default, or `optional`) under the customer's
// id as Kashier's customer reference. Kashier sends the token on the webhook outside the signed
// keys, so this driver never takes it from there: once an inquiry finds the payment paid, it
// reads the card from Kashier's transaction record (secret key) and keeps it only if the
// customer's saved-card list (`Kashier-Hash`) holds it. A saved card is charged with the
// pay-with-token API (`interactionSource` option `token_interaction_source`, `MOTO` by
// default); the charge settles on creation, or asks for 3-D Secure. A charge has no session: its
// provider reference is Kashier's order id, and its inquiry reads the transaction record by your
// reference.
package kashier

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"math"
	"slices"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

// SignatureHeader is the webhook signature header.
const SignatureHeader = "x-kashier-signature"

// RedirectFields are the redirect parameters Kashier signs, in order.
var RedirectFields = []string{
	"paymentStatus", "cardDataToken", "maskedCard", "merchantOrderId", "orderId", "cardBrand",
	"orderReference", "transactionId", "amount", "currency",
}

// SignedWebhookKeys are the webhook fields that must be in `signatureKeys`: everything the
// pipeline uses to locate and settle the payment. A webhook that doesn't sign them is rejected.
var SignedWebhookKeys = []string{"amount", "currency", "kashierOrderId", "merchantOrderId", "status"}

func api(config *gateway.DriverConfig) string {
	return config.BaseURL("https://test-api.kashier.io", "https://api.kashier.io")
}

func fep(config *gateway.DriverConfig) string {
	u, ok := config.Get("fep_url")
	if !ok {
		if config.Mode.IsLive() {
			u = "https://fep.kashier.io"
		} else {
			u = "https://test-fep.kashier.io"
		}
	}
	return strings.TrimRight(u, "/")
}

func asciiUpper(s string) string {
	b := []byte(s)
	for i, c := range b {
		if c >= 'a' && c <= 'z' {
			b[i] = c - 32
		}
	}
	return string(b)
}

func asciiLower(s string) string {
	b := []byte(s)
	for i, c := range b {
		if c >= 'A' && c <= 'Z' {
			b[i] = c + 32
		}
	}
	return string(b)
}

func asciiEqualFold(a, b string) bool { return asciiLower(a) == asciiLower(b) }

// OrderHash is the order hash Kashier's hosted page and Direct API check:
// `hex(HMAC_SHA256(api_key, "/?payment={mid}.{order}.{amount}.{currency}"))`, with
// `.{customer_reference}` appended when the payment saves or uses a card token.
func OrderHash(apiKey, merchantID, order, amount, currency string, customerReference *string) string {
	path := fmt.Sprintf("/?payment=%s.%s.%s.%s", merchantID, order, amount, currency)
	if customerReference != nil {
		path += "." + *customerReference
	}
	return signature.HMACSHA256Hex([]byte(apiKey), []byte(path))
}

// TokenizationHash is the `Kashier-Hash` of the saved-card (tokenization) API:
// `hex(HMAC_SHA256(api_key, "/?tokenization={mid}.{customer_reference}"))`.
func TokenizationHash(apiKey, merchantID, customerReference string) string {
	return signature.HMACSHA256Hex([]byte(apiKey), []byte("/?tokenization="+merchantID+"."+customerReference))
}

// IsOrderID reports whether value is a Kashier order id (a UUID) rather than a payment session
// id (a 24-digit hex id): a saved-card charge has no session, and its provider reference is the
// order id.
func IsOrderID(value string) bool {
	parts := strings.Split(value, "-")
	if len(parts) != 5 {
		return false
	}
	for i, n := range []int{8, 4, 4, 4, 12} {
		if len(parts[i]) != n {
			return false
		}
		for j := 0; j < len(parts[i]); j++ {
			c := parts[i][j]
			if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F') {
				return false
			}
		}
	}
	return true
}

func stringKeys(data any) []string {
	v, _ := gateway.Pointer(data, "/signatureKeys")
	list, _ := v.([]any)
	var keys []string
	for _, k := range list {
		if s, ok := k.(string); ok {
			keys = append(keys, s)
		}
	}
	return keys
}

// WebhookSignatureString is the string a webhook is signed over: `data.signatureKeys` sorted,
// `key=rfc3986(value)` joined with `&`.
func WebhookSignatureString(data any) string {
	keys := stringKeys(data)
	sort.Strings(keys)
	obj, _ := data.(map[string]any)
	parts := make([]string, 0, len(keys))
	for _, key := range keys {
		value := ""
		if v, ok := obj[key]; ok {
			value = signedText(v)
		}
		parts = append(parts, key+"="+signature.RFC3986(value))
	}
	return strings.Join(parts, "&")
}

// signedText is a value as Kashier's Node servers write it into the signed string: whole
// numbers without a fraction (`100.0` is `100`), everything else as gateway.ValueText.
func signedText(value any) string {
	if n, ok := value.(json.Number); ok {
		text := n.String()
		_, intErr := strconv.ParseInt(text, 10, 64)
		_, uintErr := strconv.ParseUint(text, 10, 64)
		if intErr != nil && uintErr != nil {
			if f, err := strconv.ParseFloat(text, 64); err == nil && f == math.Trunc(f) && math.Abs(f) < 1e15 {
				return strconv.FormatInt(int64(f), 10)
			}
		}
	}
	return gateway.ValueText(value)
}

func headers(config *gateway.DriverConfig) ([]gateway.Header, error) {
	secret, err := config.Secret("secret_key")
	if err != nil {
		return nil, err
	}
	apiKey, err := config.Secret("api_key")
	if err != nil {
		return nil, err
	}
	return []gateway.Header{{Name: "Authorization", Value: secret}, {Name: "api-key", Value: apiKey}}, nil
}

func allowedMethods(methods []gateway.Method) (string, bool) {
	var out []string
	for _, method := range methods {
		var value string
		switch method.Type {
		case gateway.MethodCard, gateway.MethodMeeza:
			value = "card"
		case gateway.MethodWallet:
			value = "wallet"
		case gateway.MethodBankInstallments:
			value = "bank_installments"
		case gateway.MethodBnpl:
			if method.Provider == "valu" {
				value = "bnpl[valu]"
			} else {
				value = "bnpl"
			}
		case gateway.MethodApplePay:
			value = "apple_pay"
		case gateway.MethodInstaPay:
			value = "instapay"
		case gateway.MethodOther:
			value = method.Value
		default:
			continue
		}
		if !slices.Contains(out, value) {
			out = append(out, value)
		}
	}
	if len(out) == 0 {
		return "", false
	}
	return strings.Join(out, ","), true
}

// StatusOf normalises a Kashier session or transaction status.
func StatusOf(raw string) gateway.Status {
	switch asciiUpper(raw) {
	case "PAID", "SUCCESS", "SUCCESSFUL", "CAPTURED":
		return gateway.StatusPaid
	case "AUTHORIZED":
		return gateway.StatusAuthorized
	case "REFUNDED":
		return gateway.StatusRefunded
	case "PARTIALLY_REFUNDED":
		return gateway.StatusPartiallyRefunded
	case "VOIDED", "REVERSED":
		return gateway.StatusVoided
	case "FAILED", "FAILURE", "REJECTED":
		return gateway.StatusFailed
	case "EXPIRED", "ABANDONED":
		return gateway.StatusExpired
	case "CANCELLED", "CANCELED":
		return gateway.StatusCancelled
	}
	return gateway.StatusPending
}

func methodOf(data any) *gateway.Method {
	raw, ok := gateway.Text(data, "/method")
	if !ok {
		return nil
	}
	var m gateway.Method
	switch method := asciiLower(raw); method {
	case "card":
		m = gateway.Card
	case "wallet":
		m = gateway.Wallet("any")
	case "bank_installments", "installments":
		m = gateway.Simple(gateway.MethodBankInstallments)
	case "valu":
		m = gateway.Valu
	case "bnpl":
		m = gateway.Bnpl("any")
	default:
		m = gateway.OtherMethod(method)
	}
	return &m
}

func errorFields(body any) (string, string) {
	code, _ := gateway.FirstText(body, "/status", "/error/code", "/response/code")
	message, _ := gateway.FirstText(body, "/message", "/error/message", "/response/message", "/messages/en")
	return code, message
}

func amountOf(value any, pointer string, currency *string) *gateway.Money {
	cur := gateway.EGP
	if currency != nil {
		if c, err := gateway.ParseCurrency(*currency); err == nil {
			cur = c
		}
	}
	v, ok := gateway.Pointer(value, pointer)
	if !ok {
		return nil
	}
	m, err := gateway.MoneyFromJSONMajor(v, cur)
	if err != nil {
		return nil
	}
	return &m
}

func textPtr(value any, pointer string) *string {
	if t, ok := gateway.Text(value, pointer); ok {
		return &t
	}
	return nil
}

func firstTextPtr(value any, pointers ...string) *string {
	if t, ok := gateway.FirstText(value, pointers...); ok {
		return &t
	}
	return nil
}

func operationOf(value string) (gateway.OperationStatus, bool) {
	switch asciiUpper(value) {
	case "SUCCESS":
		return gateway.OperationSucceeded, true
	case "PENDING", "REFUND_PENDING", "INITIATED":
		return gateway.OperationPending, true
	case "FAILURE", "FAILED", "DECLINED", "ERROR", "REJECTED":
		return gateway.OperationFailed, true
	}
	return "", false
}

// OperationStatus is the outcome of a refund, void or capture answer. Kashier documents two
// shapes: `response.result` with the resulting *order* state in `response.status`
// (`PARTIALLY_REFUNDED`, `CANCELLED`, ...), or `response.status` holding the transaction's own
// outcome (`SUCCESS`). The top-level `status` only says the request was processed, so it decides
// only when the response says neither.
func OperationStatus(body any) gateway.OperationStatus {
	if result, ok := gateway.Text(body, "/response/result"); ok {
		if outcome, ok := operationOf(result); ok {
			return outcome
		}
		return gateway.OperationFailed
	}
	if status, ok := gateway.Text(body, "/response/status"); ok {
		if outcome, ok := operationOf(status); ok {
			return outcome
		}
	}
	if status, ok := gateway.Text(body, "/status"); ok {
		if outcome, ok := operationOf(status); ok {
			return outcome
		}
	}
	return gateway.OperationFailed
}

func wantsSavedCard(request *gateway.CheckoutRequest) bool {
	v, ok := request.Options["save_card"].(bool)
	return ok && v
}

// customerReference is the customer reference a saved card lives under: the customer's own id.
func customerReference(request *gateway.CheckoutRequest) (string, error) {
	if request.Customer.ID == nil || *request.Customer.ID == "" {
		return "", gateway.ErrInvalidRequest("a Kashier saved card needs the customer's id")
	}
	return *request.Customer.ID, nil
}

// orderStatusOf is a Kashier order status (the reconciliation vocabulary) as a payment status.
func orderStatusOf(raw string) gateway.Status {
	switch upper := asciiUpper(raw); upper {
	case "CAPTURED":
		return gateway.StatusPaid
	case "INITIATED", "PENDING", "AUTHENTICATION_INITIATED":
		return gateway.StatusPending
	default:
		return StatusOf(upper)
	}
}

func composite(order, transaction *string) *string {
	switch {
	case order != nil && transaction != nil:
		v := *order + ":" + *transaction
		return &v
	case order != nil:
		v := *order
		return &v
	}
	return nil
}

// transactionInquiry is the inquiry a transaction record (the transactions API) answers.
func transactionInquiry(record any, payment *gateway.PaymentRef) *gateway.Inquiry {
	rawStatus, ok := gateway.FirstText(record, "/lastStatus", "/status")
	if !ok {
		rawStatus = "UNKNOWN"
	}
	var status gateway.Status
	switch {
	case asciiEqualFold(rawStatus, "Approved"):
		status = gateway.StatusPaid
	case asciiEqualFold(rawStatus, "Rejected"):
		status = gateway.StatusFailed
	default:
		status = orderStatusOf(rawStatus)
	}
	inquiry := gateway.NewInquiry(status, rawStatus)
	inquiry.Reference = gateway.Ptr(payment.Reference)
	order := firstTextPtr(record, "/id", "/order/orderId")
	inquiry.ProviderReference = order
	inquiry.TransactionID = composite(order, textPtr(record, "/transactionId"))
	currency := textPtr(record, "/currency")
	for _, pointer := range []string{"/totalCapturedAmount", "/totalAuthorizedAmount", "/amount"} {
		if m := amountOf(record, pointer, currency); m != nil && m.Minor > 0 {
			inquiry.Amount = m
			break
		}
	}
	if m := amountOf(record, "/totalRefundedAmount", currency); m != nil && m.Minor > 0 {
		inquiry.Refunded = m
	}
	inquiry.Method = methodOf(record)
	inquiry.Raw = gateway.RedactedValue(record, nil)
	return inquiry
}

// savedCardOf is the saved card token names in a Retrieve-tokens answer for customer, with the
// brand from the payment's transaction record; nil when the customer's list doesn't hold it.
func savedCardOf(body any, token, customer string, record any) *gateway.CardToken {
	v, _ := gateway.Pointer(body, "/response/paymentMethods")
	methods, ok := v.([]any)
	if !ok {
		return nil
	}
	var saved any
	found := false
	for _, method := range methods {
		cardToken, ok := gateway.Text(method, "/card/cardToken")
		if !ok || cardToken != token {
			continue
		}
		if owner, ok := gateway.Text(method, "/customer/reference"); ok && owner != customer {
			continue
		}
		saved, found = method, true
		break
	}
	if !found {
		return nil
	}
	card := gateway.NewCardToken(token)
	number, ok := gateway.FirstText(saved, "/card/number")
	if !ok {
		number, _ = gateway.Text(record, "/sourceOfFunds/cardInfo/maskedCard")
	}
	var digits strings.Builder
	for i := 0; i < len(number); i++ {
		if number[i] >= '0' && number[i] <= '9' {
			digits.WriteByte(number[i])
		}
	}
	if d := digits.String(); len(d) >= 4 {
		card.LastFour = gateway.Ptr(d[len(d)-4:])
	}
	card.Brand = textPtr(record, "/sourceOfFunds/cardInfo/cardBrand")
	if m, ok := gateway.Text(saved, "/card/expiry/month"); ok {
		if n, err := strconv.ParseUint(m, 10, 8); err == nil {
			card.ExpiryMonth = gateway.Ptr(int(n))
		}
	}
	if y, ok := gateway.Text(saved, "/card/expiry/year"); ok {
		if n, err := strconv.ParseUint(y, 10, 16); err == nil {
			year := int(n)
			if year < 100 {
				year += 2000
			}
			card.ExpiryYear = &year
		}
	}
	return card
}

// tokenChargeCheckout is the checkout a pay-with-token answer describes: settled on creation
// (`CAPTURED`), held (`AUTHORIZED`), waiting for 3-D Secure (`AUTHENTICATION_INITIATED` with a
// redirect URL), or declined.
func tokenChargeCheckout(config *gateway.DriverConfig, request *gateway.CheckoutRequest, http *gateway.HTTP, sent, body any) (*gateway.Checkout, error) {
	response, ok := gateway.Pointer(body, "/response")
	if !ok {
		response = nil
	}
	rawStatus, ok := gateway.Text(response, "/status")
	if !ok {
		rawStatus, _ = gateway.Text(body, "/status")
	}
	rawStatus = asciiUpper(rawStatus)
	order := textPtr(response, "/orderId")
	redirect, hasRedirect := gateway.FirstText(response, "/authentication/redirectUrl", "/authentication/redirectURL")
	awaiting := gateway.AwaitApproval("saved_card", nil)
	var status gateway.Status
	var action gateway.Action
	switch rawStatus {
	case "CAPTURED", "SUCCESS":
		status, action = gateway.StatusPaid, awaiting
	case "AUTHORIZED":
		status, action = gateway.StatusAuthorized, awaiting
	case "AUTHENTICATION_INITIATED", "PENDING", "INITIATED":
		if hasRedirect {
			status, action = gateway.StatusRequiresAction, gateway.Redirect(redirect)
		} else {
			status, action = gateway.StatusPending, awaiting
		}
	case "FAILURE", "FAILED", "DECLINED", "REJECTED", "ERROR":
		// Kashier answered and turned the charge down: nothing was taken.
		return nil, http.ProviderError(&gateway.ProviderResponse{
			Status: 402,
			Body:   body,
			Text:   string(gateway.MustJSON(body)),
		}, errorFields)
	default:
		// An answer this driver doesn't know: not settled, not refused; reconciliation asks.
		status, action = gateway.StatusPending, awaiting
	}
	// What settles is what Kashier says it charged, not what was asked.
	amount := request.Amount
	if status == gateway.StatusPaid || status == gateway.StatusAuthorized {
		m := amountOf(response, "/amount", textPtr(response, "/currency"))
		if m == nil {
			return nil, gateway.ErrDecode(config.Name, "the token charge answer has no amount")
		}
		amount = *m
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: order,
		Status:            status,
		Action:            action,
		Amount:            amount,
		RawRequest:        http.Redact(sent),
		RawResponse:       http.Redact(body),
	}, nil
}

func truncate(s string, n int) string {
	r := []rune(s)
	if len(r) > n {
		r = r[:n]
	}
	return string(r)
}

func withReference(request *gateway.CheckoutRequest) map[string]any {
	metadata := make(map[string]any, len(request.Metadata)+1)
	for k, v := range request.Metadata {
		metadata[k] = v
	}
	metadata["reference"] = request.Reference
	return metadata
}

// Gateway is the Kashier driver.
type Gateway struct{ gateway.Base }

// New is the `kashier` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "kashier"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"secret_key", "api_key"},
		Options:  []string{"merchant_id", "base_url", "fep_url", "save_card_mode", "token_interaction_source"},
		Required: []string{"secret_key", "api_key", "merchant_id"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpVoid, gateway.OpWebhook, gateway.OpReturn, gateway.OpChargeSavedCard},
		Methods:                []string{"card", "wallet", "bank_installments", "bnpl", "apple_pay", "meeza", "instapay"},
		SignatureCoversOutcome: true,
		PartialRefunds:         true,
		Currencies:             gateway.NewCurrencyFacts(),
	}
}

// Checkout creates a payment session and returns its hosted page.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	hdrs, err := headers(config)
	if err != nil {
		return nil, err
	}
	merchantID, err := config.Require("merchant_id")
	if err != nil {
		return nil, err
	}
	if request.ReturnURL == nil {
		return nil, gateway.ErrInvalidRequest("Kashier needs a return URL (merchantRedirect)")
	}
	seconds := int64(3600)
	if request.ExpiresIn != nil {
		if *request.ExpiresIn <= math.MaxInt64 {
			seconds = int64(*request.ExpiresIn)
		}
	}
	now := gateway.Now(ctx)
	// The latest representable instant is 9999-12-31T23:59:59Z.
	const maxUnix = 253402300799
	if seconds > maxUnix-now.Unix() {
		return nil, gateway.ErrInvalidRequest("the expiry of %d seconds is out of range", seconds)
	}
	expireAt := time.Unix(now.Unix()+seconds, int64(now.Nanosecond())).UTC().Format(time.RFC3339Nano)
	customerRef := request.Reference
	if request.Customer.ID != nil {
		customerRef = *request.Customer.ID
	}
	customer := map[string]any{"email": request.Customer.Email, "reference": customerRef}
	body := map[string]any{
		"expireAt":           expireAt,
		"maxFailureAttempts": 3,
		"paymentType":        "credit",
		"amount":             request.Amount.Decimal(),
		"currency":           request.Amount.Currency.Code(),
		"order":              request.Reference,
		"merchantId":         merchantID,
		"merchantRedirect":   *request.ReturnURL,
		"type":               "one-time",
		"display":            string(request.Language),
		"interactionSource":  "ECOMMERCE",
		"customer":           customer,
		"metaData":           withReference(request),
	}
	if request.WebhookURL != nil {
		body["serverWebhook"] = *request.WebhookURL
	}
	if methods, ok := allowedMethods(request.Methods); ok {
		body["allowedMethods"] = methods
	}
	if request.Description != nil {
		body["description"] = truncate(*request.Description, 119)
	}
	if wantsSavedCard(request) {
		// Kashier saves the card under the customer reference: it must be the customer's own
		// id, the same one a later charge sends.
		reference, err := customerReference(request)
		if err != nil {
			return nil, err
		}
		customer["reference"] = reference
		mode := config.GetOr("save_card_mode", "forced")
		if mode != "forced" && mode != "optional" {
			return nil, gateway.ErrConfig("Kashier option save_card_mode must be `forced` or `optional`, not `%s`", mode)
		}
		body["saveCard"] = mode
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, api(config)+"/v3/payment/sessions", hdrs, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	session, ok := gateway.FirstText(response.Body, "/_id", "/data/_id", "/id")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the session has no _id")
	}
	link, ok := gateway.FirstText(response.Body, "/sessionUrl", "/data/sessionUrl")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the session has no sessionUrl")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &session,
		Status:            gateway.StatusPending,
		Action:            gateway.HostedSession(session, link, nil, nil),
		Amount:            request.Amount,
		RawRequest:        http.Redact(body),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire reads the payment session, or the transaction record of a payment with no session
// (a saved-card charge); a paid payment that saves a card reads the saved card too.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	var inquiry *gateway.Inquiry
	var err error
	if payment.ProviderReference != nil && !IsOrderID(*payment.ProviderReference) {
		inquiry, err = inquireSession(ctx, config, payment, *payment.ProviderReference)
	} else {
		// A saved-card charge (or a charge whose answer was lost): no session to ask.
		inquiry, err = inquireTransaction(ctx, config, payment)
	}
	if err != nil {
		return nil, err
	}
	if (inquiry.Status == gateway.StatusPaid || inquiry.Status == gateway.StatusAuthorized) && payment.SaveCardFor != nil {
		card, err := savedCard(ctx, config, payment, *payment.SaveCardFor)
		if err != nil {
			slog.WarnContext(ctx, "egypay kashier saved card lookup failed", "reference", payment.Reference, "error", err.Error())
		} else {
			inquiry.Card = card
		}
	}
	return inquiry, nil
}

// ChargeSaved charges a saved card with the pay-with-token API.
func (*Gateway) ChargeSaved(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest, card *gateway.CardToken) (*gateway.Checkout, error) {
	apiKey, err := config.Secret("api_key")
	if err != nil {
		return nil, err
	}
	merchantID, err := config.Require("merchant_id")
	if err != nil {
		return nil, err
	}
	customer, err := customerReference(request)
	if err != nil {
		return nil, err
	}
	token := card.Token
	if token == "" {
		return nil, gateway.ErrInvalidRequest("an empty Kashier card token")
	}
	amount := request.Amount.Decimal()
	currency := request.Amount.Currency.Code()
	hash := OrderHash(apiKey, merchantID, request.Reference, amount, currency, &customer)
	source := config.GetOr("token_interaction_source", "MOTO")
	reconciliation := map[string]any{}
	if request.WebhookURL != nil {
		reconciliation["webhookUrl"] = *request.WebhookURL
	}
	if request.ReturnURL != nil {
		reconciliation["merchantRedirect"] = *request.ReturnURL
		reconciliation["redirect"] = true
	}
	order := map[string]any{
		"reference": request.Reference,
		"amount":    amount,
		"currency":  currency,
	}
	if request.Description != nil {
		order["description"] = truncate(*request.Description, 119)
	}
	enable3DS, _ := request.Options["enable_3ds"].(bool)
	body := map[string]any{
		"apiOperation": "PAY",
		"paymentMethod": map[string]any{
			"type": "CARD",
			"card": map[string]any{"cardToken": token, "enable3DS": enable3DS},
		},
		"order":             order,
		"customer":          map[string]any{"reference": customer},
		"interactionSource": source,
		"reconciliation":    reconciliation,
		"metaData":          withReference(request),
		"merchantId":        merchantID,
		"timestamp":         strconv.FormatInt(gateway.Now(ctx).UnixMilli(), 10),
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, fep(config)+"/v3/orders", []gateway.Header{{Name: "Kashier-Hash", Value: hash}}, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return tokenChargeCheckout(config, request, http, body, response.Body)
}

// Refund refunds part or all of the order's pay transaction.
func (*Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	reason := "Refund"
	if request.Reason != nil {
		reason = *request.Reason
	}
	return operate(ctx, config, payment, map[string]any{
		"apiOperation": "REFUND",
		"reason":       reason,
		"transaction":  map[string]any{"amount": json.Number(gateway.NumberText(json.Number(request.Amount.Decimal())))},
	}, request.Amount)
}

// Void voids the order's pay transaction.
func (*Gateway) Void(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	return operate(ctx, config, payment, map[string]any{
		"apiOperation": "VOID",
		"transaction":  map[string]any{},
	}, payment.Amount)
}

// ParseWebhook verifies and reads an `x-kashier-signature` webhook.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	apiKey, err := config.Secret("api_key")
	if err != nil {
		return nil, err
	}
	received, ok := request.Header(SignatureHeader)
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	payload, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	obj, _ := payload.(map[string]any)
	data, ok := obj["data"]
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the webhook has no `data`")
	}
	rawKeys, _ := gateway.Pointer(data, "/signatureKeys")
	if list, ok := rawKeys.([]any); !ok || len(list) == 0 {
		// Without the signed key list nothing can be verified: fail closed.
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	expected := signature.HMACSHA256Hex([]byte(apiKey), []byte(WebhookSignatureString(data)))
	if !signature.HexEq(expected, received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	// Everything used to locate or settle the payment must be signed.
	signed := stringKeys(data)
	for _, key := range SignedWebhookKeys {
		if !slices.Contains(signed, key) {
			return nil, gateway.ErrMissingSignature(config.Name)
		}
	}
	eventName, ok := gateway.Text(payload, "/event")
	if !ok {
		eventName = "pay"
	}
	eventName = asciiLower(eventName)
	outcome, _ := gateway.Text(data, "/status")
	outcome = asciiUpper(outcome)
	kind, status := gateway.WebhookPayment, gateway.Status("")
	switch {
	case eventName == "refund" && outcome == "SUCCESS":
		kind, status = gateway.WebhookRefund, gateway.StatusRefunded
	case eventName == "partial_refund" && outcome == "SUCCESS":
		kind, status = gateway.WebhookRefund, gateway.StatusPartiallyRefunded
	case (eventName == "void" || eventName == "reversal") && outcome == "SUCCESS":
		kind, status = gateway.WebhookVoid, gateway.StatusVoided
	// A failed or pending refund/void leaves the payment as it was.
	case eventName == "refund" || eventName == "partial_refund":
		kind, status = gateway.WebhookRefund, gateway.StatusPaid
	case eventName == "void" || eventName == "reversal":
		kind, status = gateway.WebhookVoid, gateway.StatusPaid
	// A successful `reject` turns the payment down (an instalment or BNPL application).
	case eventName == "reject" && outcome == "SUCCESS":
		status = gateway.StatusFailed
	case eventName == "authorize" && outcome == "SUCCESS":
		status = gateway.StatusAuthorized
	case outcome == "SUCCESS":
		status = gateway.StatusPaid
	case outcome == "FAILURE":
		status = gateway.StatusFailed
	default:
		status = StatusOf(outcome)
	}
	transaction, _ := gateway.Text(data, "/transactionId")
	event := gateway.NewWebhookEvent(config.Name, status, eventName+":"+outcome,
		transaction+":"+eventName+":"+outcome)
	event.Kind = kind
	event.Reference = textPtr(data, "/merchantOrderId")
	event.ProviderReference = textPtr(data, "/kashierOrderId")
	if event.ProviderReference != nil {
		event.TransactionID = gateway.Ptr(*event.ProviderReference + ":" + transaction)
	}
	event.Amount = amountOf(data, "/amount", textPtr(data, "/currency"))
	event.Method = methodOf(data)
	event.Raw = gateway.RedactedValue(payload, config.SecretValues())
	return event, nil
}

// VerifyReturn verifies a signed redirect.
func (*Gateway) VerifyReturn(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	apiKey, err := config.Secret("api_key")
	if err != nil {
		return nil, err
	}
	fields := request.Fields()
	received, ok := fields["signature"]
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	parts := make([]string, 0, len(RedirectFields))
	for _, key := range RedirectFields {
		// Absent is `null`; present but empty stays empty (the docs' sample).
		value, ok := fields[key]
		if !ok {
			value = "null"
		}
		parts = append(parts, key+"="+value)
	}
	message := strings.Join(parts, "&")
	if !signature.HexEq(signature.HMACSHA256Hex([]byte(apiKey), []byte(message)), received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	out := &gateway.ReturnOutcome{Verified: true}
	if v, ok := fields["merchantOrderId"]; ok {
		out.Reference = &v
	}
	if v, ok := fields["orderId"]; ok {
		out.ProviderReference = &v
	}
	return out, nil
}

func inquireSession(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, session string) (*gateway.Inquiry, error) {
	hdrs, err := headers(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.Get(ctx, api(config)+"/v3/payment/sessions/"+session+"/payment", hdrs, nil)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	body := response.Body
	if obj, ok := response.Body.(map[string]any); ok {
		if data, ok := obj["data"]; ok {
			body = data
		}
	}
	rawStatus, ok := gateway.Text(body, "/status")
	if !ok {
		rawStatus = "UNKNOWN"
	}
	inquiry := gateway.NewInquiry(StatusOf(rawStatus), rawStatus)
	inquiry.Reference = firstTextPtr(body, "/merchantOrderId", "/order")
	if inquiry.Reference == nil {
		inquiry.Reference = gateway.Ptr(payment.Reference)
	}
	inquiry.ProviderReference = gateway.Ptr(session)
	// The documented session payment carries Kashier's `orderId` ("NA" until there is one) and
	// no transaction id: a refund then targets the order's pay transaction.
	order := textPtr(body, "/kashierOrderId")
	if order == nil {
		order = textPtr(body, "/orderId")
	}
	if order != nil && asciiEqualFold(*order, "NA") {
		order = nil
	}
	inquiry.TransactionID = composite(order, textPtr(body, "/transactionId"))
	inquiry.Amount = amountOf(body, "/amount", textPtr(body, "/currency"))
	inquiry.Method = methodOf(body)
	inquiry.Raw = http.Redact(response.Body)
	return inquiry, nil
}

// findTransaction is the newest payment transaction Kashier recorded for reference (the
// transactions API matches the merchant order id partially: only an exact match counts).
func findTransaction(ctx context.Context, config *gateway.DriverConfig, reference string) (any, bool, error) {
	secret, err := config.Secret("secret_key")
	if err != nil {
		return nil, false, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.Get(ctx, api(config)+"/v2/aggregator/transactions",
		[]gateway.Header{{Name: "Authorization", Value: secret}},
		[]gateway.QueryPair{{Name: "search", Value: reference}, {Name: "sortType", Value: "-1"}, {Name: "limit", Value: "50"}})
	if err != nil {
		return nil, false, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, false, err
	}
	var list any
	if obj, ok := response.Body.(map[string]any); ok {
		if v, ok := obj["body"]; ok {
			list = v
		} else {
			list = obj["data"]
		}
	}
	records, _ := list.([]any)
	for _, record := range records {
		id, ok := gateway.Text(record, "/merchantOrderId")
		if !ok || id != reference {
			continue
		}
		if kind, ok := gateway.Text(record, "/type"); ok && !asciiEqualFold(kind, "PAYMENT") {
			continue
		}
		return record, true, nil
	}
	return nil, false, nil
}

// inquireTransaction reads a payment with no session (a saved-card charge) from Kashier's
// transaction record.
func inquireTransaction(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	record, ok, err := findTransaction(ctx, config, payment.Reference)
	if err != nil {
		return nil, err
	}
	if !ok {
		// Nothing recorded (yet): neither paid nor failed.
		inquiry := gateway.NewInquiry(gateway.StatusPending, "NOT_FOUND")
		inquiry.Reference = gateway.Ptr(payment.Reference)
		return inquiry, nil
	}
	return transactionInquiry(record, payment), nil
}

// savedCard is the card a paid payment saved: the token on Kashier's transaction record, kept
// only if the customer's saved-card list holds it (so a one-time token never becomes a saved
// card).
func savedCard(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, customer string) (*gateway.CardToken, error) {
	record, ok, err := findTransaction(ctx, config, payment.Reference)
	if err != nil || !ok {
		return nil, err
	}
	token, ok := gateway.Text(record, "/sourceOfFunds/cardInfo/cardDataToken")
	if !ok {
		return nil, nil
	}
	apiKey, err := config.Secret("api_key")
	if err != nil {
		return nil, err
	}
	merchantID, err := config.Require("merchant_id")
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.Get(ctx, fep(config)+"/v3/cards/customer",
		[]gateway.Header{{Name: "Kashier-Hash", Value: TokenizationHash(apiKey, merchantID, customer)}},
		[]gateway.QueryPair{{Name: "customerReference", Value: customer}, {Name: "merchantId", Value: merchantID}})
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return savedCardOf(response.Body, token, customer, record), nil
}

func operate(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, body map[string]any, amount gateway.Money) (*gateway.OperationResult, error) {
	// A saved-card charge settles on creation with only Kashier's order id.
	var target string
	switch {
	case payment.TransactionID != nil && *payment.TransactionID != "":
		target = *payment.TransactionID
	case payment.ProviderReference != nil && IsOrderID(*payment.ProviderReference):
		target = *payment.ProviderReference
	default:
		id, err := payment.RequireTransactionID(config.Name)
		if err != nil {
			return nil, err
		}
		target = id
	}
	order := target
	if o, transaction, ok := strings.Cut(target, ":"); ok {
		body["transaction"].(map[string]any)["targetTransactionId"] = transaction
		order = o
	}
	// No transaction id: Kashier refunds (or voids) the order's pay transaction.
	secret, err := config.Secret("secret_key")
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.PutJSON(ctx, fep(config)+"/v3/orders/"+order,
		[]gateway.Header{{Name: "Authorization", Value: secret}}, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return &gateway.OperationResult{
		Status:     OperationStatus(response.Body),
		ProviderID: firstTextPtr(response.Body, "/response/transactionId", "/transactionId"),
		Amount:     amount,
		Raw:        http.Redact(response.Body),
	}, nil
}
