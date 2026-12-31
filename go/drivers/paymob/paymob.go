// Package paymob is the Paymob driver (Unified Intention API, `paymob`) and the legacy Accept
// API driver (`paymob_legacy`, iframe, wallet and kiosk payments).
package paymob

import (
	"context"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

const defaultBase = "https://accept.paymob.com"

// HMACFields are the transaction fields Paymob signs, in order.
var HMACFields = []string{
	"amount_cents", "created_at", "currency", "error_occured", "has_parent_transaction", "id",
	"integration_id", "is_3d_secure", "is_auth", "is_capture", "is_refunded",
	"is_standalone_payment", "is_voided", "order.id", "owner", "pending", "source_data.pan",
	"source_data.sub_type", "source_data.type", "success",
}

var booleanFields = map[string]bool{
	"error_occured": true, "has_parent_transaction": true, "is_3d_secure": true, "is_auth": true,
	"is_capture": true, "is_refunded": true, "is_standalone_payment": true, "is_voided": true,
	"pending": true, "success": true,
}

func base(config *gateway.DriverConfig) string { return config.BaseURL(defaultBase, defaultBase) }

func pointer(field string) string { return "/" + strings.ReplaceAll(field, ".", "/") }

// TransactionHMACString is the string a transaction callback's HMAC signs: the signed fields'
// values concatenated (booleans as true/false, missing ones empty).
func TransactionHMACString(obj any) string {
	var b strings.Builder
	for _, field := range HMACFields {
		value, ok := gateway.Pointer(obj, pointer(field))
		if booleanFields[field] {
			flag, _ := value.(bool)
			b.WriteString(strconv.FormatBool(ok && flag))
			continue
		}
		if ok {
			b.WriteString(gateway.ValueText(value))
		}
	}
	return b.String()
}

// ReturnHMACString is the string a browser return's HMAC signs (the query's fields; `order.id`
// is the `order` or `order_id` parameter).
func ReturnHMACString(query map[string]string) string {
	var b strings.Builder
	for _, field := range HMACFields {
		if field == "order.id" {
			if v, ok := query["order"]; ok {
				b.WriteString(v)
			} else {
				b.WriteString(query["order_id"])
			}
			continue
		}
		b.WriteString(query[field])
	}
	return b.String()
}

func hmacOf(config *gateway.DriverConfig, message string) (string, error) {
	secret, err := config.Secret("hmac_secret")
	if err != nil {
		return "", err
	}
	return signature.HMACSHA512Hex([]byte(secret), []byte(message)), nil
}

// flag reads a boolean flag with the signer's rule (TransactionHMACString): only JSON true is
// true. A string "true" signs as false, so it must read as false too, or a signature over a
// declined transaction would verify a body that claims success.
func flag(value any, ptr string) bool {
	v, _ := gateway.Pointer(value, ptr)
	t, ok := v.(bool)
	return ok && t
}

func integer(value any, ptr string) (int64, bool) {
	v, _ := gateway.Pointer(value, ptr)
	switch t := v.(type) {
	case json.Number:
		n, err := t.Int64()
		return n, err == nil
	case string:
		n, err := strconv.ParseInt(t, 10, 64)
		return n, err == nil
	}
	return 0, false
}

func text(value any, ptr string) *string {
	if t, ok := gateway.Text(value, ptr); ok {
		return &t
	}
	return nil
}

func firstText(value any, ptrs ...string) *string {
	if t, ok := gateway.FirstText(value, ptrs...); ok {
		return &t
	}
	return nil
}

// TransactionStatus maps a transaction object to a status and its raw name.
func TransactionStatus(obj any) (gateway.Status, string) {
	amount, _ := integer(obj, "/amount_cents")
	refunded, _ := integer(obj, "/refunded_amount_cents")
	switch {
	case flag(obj, "/is_voided"):
		return gateway.StatusVoided, "voided"
	case flag(obj, "/is_refunded"):
		if refunded > 0 && refunded < amount {
			return gateway.StatusPartiallyRefunded, "partially_refunded"
		}
		return gateway.StatusRefunded, "refunded"
	case flag(obj, "/success"):
		if flag(obj, "/is_auth") && !flag(obj, "/is_capture") {
			return gateway.StatusAuthorized, "authorized"
		}
		return gateway.StatusPaid, "success"
	case flag(obj, "/pending"):
		return gateway.StatusPending, "pending"
	}
	return gateway.StatusFailed, "failed"
}

func methodOf(obj any) *gateway.Method {
	kind, ok := gateway.Text(obj, "/source_data/type")
	if !ok {
		return nil
	}
	kind = strings.ToLower(kind)
	sub, _ := gateway.Text(obj, "/source_data/sub_type")
	sub = strings.ToLower(sub)
	var m gateway.Method
	switch kind {
	case "card":
		m = gateway.Card
	case "wallet":
		if strings.Contains(sub, "vodafone") {
			m = gateway.VodafoneCash
		} else {
			m = gateway.Wallet("any")
		}
	case "aggregator", "cash_collection", "kiosk":
		m = gateway.Kiosk("any")
	case "valu":
		m = gateway.Valu
	case "apple_pay", "applepay":
		m = gateway.Simple(gateway.MethodApplePay)
	default:
		m = gateway.OtherMethod(kind)
	}
	return &m
}

func moneyOf(obj any) *gateway.Money {
	minor, ok := integer(obj, "/amount_cents")
	if !ok {
		return nil
	}
	currency := gateway.EGP
	if code, ok := gateway.Text(obj, "/currency"); ok {
		if c, err := gateway.ParseCurrency(code); err == nil {
			currency = c
		}
	}
	m := gateway.NewMoney(minor, currency)
	return &m
}

func errorFields(body any) (string, string) {
	message, ok := gateway.FirstText(body, "/message", "/detail", "/data/message")
	if !ok {
		if m, isMap := body.(map[string]any); isMap {
			if t := string(gateway.MustJSON(m)); len(t) > 2 {
				message = t
			}
		}
	}
	code, _ := gateway.FirstText(body, "/code", "/error_code")
	return code, message
}

// IntegrationIDs picks the integration ids for methods from `integration_ids` (bare ids, or
// `kind=id` pairs): every id when methods is empty, else one per method.
func IntegrationIDs(config *gateway.DriverConfig, methods []gateway.Method) ([]any, error) {
	raw, err := config.Require("integration_ids")
	if err != nil {
		return nil, err
	}
	var bare []string
	type pair struct{ kind, id string }
	var byKind []pair
	for _, entry := range strings.Split(raw, ",") {
		entry = strings.TrimSpace(entry)
		if entry == "" {
			continue
		}
		if kind, id, ok := strings.Cut(entry, "="); ok {
			byKind = append(byKind, pair{strings.ToLower(strings.TrimSpace(kind)), strings.TrimSpace(id)})
		} else {
			bare = append(bare, entry)
		}
	}
	var ids []string
	if len(methods) == 0 {
		if len(bare) == 0 {
			for _, p := range byKind {
				ids = append(ids, p.id)
			}
		} else {
			ids = bare
		}
	} else {
		for _, method := range methods {
			if method.Type == gateway.MethodOther {
				ids = append(ids, method.Value)
				continue
			}
			var keys []string
			switch method.Type {
			case gateway.MethodCard:
				keys = []string{"card"}
			case gateway.MethodMeeza:
				keys = []string{"meeza", "card"}
			case gateway.MethodWallet:
				keys = []string{"wallet"}
			case gateway.MethodKiosk, gateway.MethodFawryReference:
				keys = []string{"kiosk"}
			case gateway.MethodBankInstallments:
				keys = []string{"installments"}
			case gateway.MethodApplePay:
				keys = []string{"apple_pay"}
			case gateway.MethodInstaPay:
				keys = []string{"instapay"}
			case gateway.MethodBnpl:
				keys = []string{method.Provider}
			}
			found := ""
			for _, p := range byKind {
				if contains(keys, p.kind) {
					found = p.id
					break
				}
			}
			if found == "" {
				first := ""
				if len(keys) > 0 {
					first = keys[0]
				}
				return nil, gateway.ErrInvalidRequest("no Paymob integration id is configured for %s (set `%s=<id>` in integration_ids)", method, first)
			}
			ids = append(ids, found)
		}
	}
	if len(ids) == 0 {
		return nil, gateway.ErrNotConfigured(config.Name, "integration_ids")
	}
	out := make([]any, len(ids))
	for i, id := range ids {
		if _, err := strconv.ParseInt(id, 10, 64); err == nil {
			out[i] = json.Number(id)
		} else {
			out[i] = id
		}
	}
	return out, nil
}

func contains(list []string, s string) bool {
	for _, v := range list {
		if v == s {
			return true
		}
	}
	return false
}

func orNA(value *string) string {
	if value == nil || *value == "" {
		return "NA"
	}
	return *value
}

func nonEmptyOrNA(value string) string {
	if value == "" {
		return "NA"
	}
	return value
}

func billingData(request *gateway.CheckoutRequest) map[string]any {
	c := request.Customer
	country := "EG"
	if c.Country != nil {
		country = *c.Country
	}
	return map[string]any{
		"first_name":   c.FirstNameOrNA(),
		"last_name":    c.LastNameOrNA(),
		"email":        nonEmptyOrNA(c.Email),
		"phone_number": nonEmptyOrNA(c.Phone),
		"street":       orNA(c.Street),
		"building":     "NA",
		"floor":        "NA",
		"apartment":    "NA",
		"city":         orNA(c.City),
		"country":      country,
		"state":        "NA",
	}
}

func truncate(s string, n int) string {
	r := []rune(s)
	if len(r) > n {
		r = r[:n]
	}
	return string(r)
}

func items(list []gateway.Item, legacy bool) []any {
	out := make([]any, 0, len(list))
	for _, item := range list {
		description := truncate(item.Name, 255)
		if item.Description != nil {
			description = *item.Description
		}
		value := map[string]any{
			"name":        truncate(item.Name, 50),
			"description": description,
			"quantity":    item.Quantity,
		}
		if legacy {
			value["amount_cents"] = item.UnitPrice.Minor
		} else {
			value["amount"] = item.UnitPrice.Minor
		}
		out = append(out, value)
	}
	return out
}

func tokenHeader(config *gateway.DriverConfig) ([]gateway.Header, error) {
	key, err := config.Secret("secret_key")
	if err != nil {
		return nil, err
	}
	return []gateway.Header{{Name: "Authorization", Value: "Token " + key}}, nil
}

func authToken(ctx context.Context, http *gateway.HTTP, config *gateway.DriverConfig) (string, error) {
	apiKey, err := config.Secret("api_key")
	if err != nil {
		return "", err
	}
	response, err := http.PostJSONReadOnly(ctx, base(config)+"/api/auth/tokens", nil, map[string]any{"api_key": apiKey})
	if err != nil {
		return "", err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return "", err
	}
	token, ok := gateway.Text(response.Body, "/token")
	if !ok {
		return "", gateway.ErrDecode(config.Name, "the auth response has no token")
	}
	return token, nil
}

func isDigits(s string) bool {
	if s == "" {
		return false
	}
	for _, r := range s {
		if r < '0' || r > '9' {
			return false
		}
	}
	return true
}

func inquireOrder(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	http := gateway.NewHTTP(config)
	token, err := authToken(ctx, http, config)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"auth_token": token, "merchant_order_id": payment.Reference}
	if payment.ProviderReference != nil && isDigits(*payment.ProviderReference) {
		body["order_id"] = *payment.ProviderReference
	}
	response, err := http.PostJSONReadOnly(ctx, base(config)+"/api/ecommerce/orders/transaction_inquiry",
		[]gateway.Header{{Name: "Authorization", Value: "Bearer " + token}}, body)
	if err != nil {
		return nil, err
	}
	if response.Status == 404 {
		inquiry := gateway.NewInquiry(gateway.StatusPending, "not_found")
		inquiry.Reference = &payment.Reference
		inquiry.Raw = http.Redact(response.Body)
		return inquiry, nil
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return inquiryFromTransaction(http, response.Body, payment), nil
}

func inquiryFromTransaction(http *gateway.HTTP, obj any, payment *gateway.PaymentRef) *gateway.Inquiry {
	status, raw := TransactionStatus(obj)
	inquiry := gateway.NewInquiry(status, raw)
	inquiry.Reference = firstText(obj, "/order/merchant_order_id", "/merchant_order_id")
	if inquiry.Reference == nil {
		inquiry.Reference = &payment.Reference
	}
	inquiry.ProviderReference = firstText(obj, "/order/id", "/order")
	inquiry.TransactionID = text(obj, "/id")
	inquiry.Amount = moneyOf(obj)
	if minor, ok := integer(obj, "/refunded_amount_cents"); ok {
		currency := gateway.EGP
		if inquiry.Amount != nil {
			currency = inquiry.Amount.Currency
		}
		m := gateway.NewMoney(minor, currency)
		inquiry.Refunded = &m
	}
	inquiry.Method = methodOf(obj)
	inquiry.Raw = http.Redact(obj)
	return inquiry
}

func operationResult(http *gateway.HTTP, response *gateway.ProviderResponse, amount gateway.Money) *gateway.OperationResult {
	body := response.Body
	status := gateway.OperationFailed
	if flag(body, "/success") {
		status = gateway.OperationSucceeded
	} else if flag(body, "/pending") {
		status = gateway.OperationPending
	}
	return &gateway.OperationResult{Status: status, ProviderID: text(body, "/id"), Amount: amount, Raw: http.Redact(body)}
}

var tokenFields = []string{"card_subtype", "created_at", "email", "id", "masked_pan", "merchant_id", "order_id", "token"}

func parseTransactionCallback(config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	received, ok := request.QueryValue("hmac")
	if !ok {
		received, ok = request.Header("hmac")
	}
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	payload, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	kind, ok := gateway.Text(payload, "/type")
	if !ok {
		kind = "TRANSACTION"
	}
	obj, ok := gateway.Pointer(payload, "/obj")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the callback has no `obj`")
	}
	var message string
	if strings.EqualFold(kind, "TOKEN") {
		var b strings.Builder
		for _, key := range tokenFields {
			if v, ok := gateway.Pointer(obj, "/"+key); ok {
				b.WriteString(gateway.ValueText(v))
			}
		}
		message = b.String()
	} else {
		message = TransactionHMACString(obj)
	}
	expected, err := hmacOf(config, message)
	if err != nil {
		return nil, err
	}
	if !signature.HexEq(expected, received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	if !strings.EqualFold(kind, "TRANSACTION") {
		return nil, gateway.ErrInvalidRequest("Paymob `%s` callbacks are not payment events", kind)
	}
	status, raw := TransactionStatus(obj)
	id, _ := gateway.Text(obj, "/id")
	event := gateway.NewWebhookEvent(config.Name, status, raw, fmt.Sprintf("%s:%s", id, status))
	switch status {
	case gateway.StatusRefunded, gateway.StatusPartiallyRefunded:
		event.Kind = gateway.WebhookRefund
	case gateway.StatusVoided:
		event.Kind = gateway.WebhookVoid
	}
	// `merchant_order_id` is not in the signed string: only the signed `order.id` locates the
	// payment, so a valid signature can't be pointed at another payment.
	event.ProviderReference = text(obj, "/order/id")
	event.TransactionID = &id
	event.Amount = moneyOf(obj)
	if event.Kind == gateway.WebhookRefund {
		if minor, ok := integer(obj, "/refunded_amount_cents"); ok && minor > 0 {
			currency := gateway.EGP
			if event.Amount != nil {
				currency = event.Amount.Currency
			}
			m := gateway.NewMoney(minor, currency)
			event.Amount = &m
		}
	}
	event.Method = methodOf(obj)
	event.Raw = gateway.RedactedValue(payload, config.SecretValues())
	return event, nil
}

func parseReturn(config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	fields := request.Fields()
	received, ok := fields["hmac"]
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	expected, err := hmacOf(config, ReturnHMACString(fields))
	if err != nil {
		return nil, err
	}
	if !signature.HexEq(expected, received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	out := &gateway.ReturnOutcome{Verified: true, Reference: gateway.StrPtr(fields["merchant_order_id"])}
	if v, ok := fields["order"]; ok {
		out.ProviderReference = &v
	} else if v, ok := fields["order_id"]; ok {
		out.ProviderReference = &v
	}
	return out, nil
}

func refundTransaction(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest, authInBody bool) (*gateway.OperationResult, error) {
	http := gateway.NewHTTP(config)
	transaction, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"transaction_id": transaction, "amount_cents": request.Amount.Minor}
	headers, err := operationAuth(ctx, http, config, body, authInBody)
	if err != nil {
		return nil, err
	}
	response, err := http.PostJSON(ctx, base(config)+"/api/acceptance/void_refund/refund", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return operationResult(http, response, request.Amount), nil
}

func operationAuth(ctx context.Context, http *gateway.HTTP, config *gateway.DriverConfig, body map[string]any, authInBody bool) ([]gateway.Header, error) {
	if !authInBody {
		return tokenHeader(config)
	}
	token, err := authToken(ctx, http, config)
	if err != nil {
		return nil, err
	}
	body["auth_token"] = token
	return nil, nil
}

func voidTransaction(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, authInBody bool) (*gateway.OperationResult, error) {
	http := gateway.NewHTTP(config)
	transaction, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	body := map[string]any{"transaction_id": transaction}
	headers, err := operationAuth(ctx, http, config, body, authInBody)
	if err != nil {
		return nil, err
	}
	response, err := http.PostJSON(ctx, base(config)+"/api/acceptance/void_refund/void", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return operationResult(http, response, payment.Amount), nil
}

func capabilities(legacy bool) gateway.Capabilities {
	methods := []string{"card", "wallet", "kiosk", "bnpl", "bank_installments", "apple_pay", "meeza"}
	if legacy {
		methods = []string{"card", "wallet", "kiosk"}
	}
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpVoid, gateway.OpWebhook, gateway.OpReturn},
		Methods:                methods,
		SignatureCoversOutcome: true,
		PartialRefunds:         true,
		Currencies:             gateway.NewCurrencyFacts(),
	}
}

// Gateway is the Paymob Unified Intention driver.
type Gateway struct{ gateway.Base }

// New is the `paymob` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "paymob"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"secret_key", "api_key", "hmac_secret"},
		Options:  []string{"public_key", "integration_ids", "base_url", "checkout_url"},
		Required: []string{"secret_key", "public_key", "hmac_secret", "integration_ids"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities { return capabilities(false) }

// Checkout creates an intention and returns its hosted checkout.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	publicKey, err := config.Require("public_key")
	if err != nil {
		return nil, err
	}
	headers, err := tokenHeader(config)
	if err != nil {
		return nil, err
	}
	methods, err := IntegrationIDs(config, request.Methods)
	if err != nil {
		return nil, err
	}
	extras := map[string]any{"reference": request.Reference}
	for k, v := range request.Metadata {
		extras[k] = v
	}
	body := map[string]any{
		"amount":            request.Amount.Minor,
		"currency":          request.Amount.Currency.Code(),
		"payment_methods":   methods,
		"items":             items(request.ItemsOrTotal(), false),
		"billing_data":      billingData(request),
		"special_reference": request.Reference,
		"extras":            extras,
	}
	if request.WebhookURL != nil {
		body["notification_url"] = *request.WebhookURL
	}
	if request.ReturnURL != nil {
		body["redirection_url"] = *request.ReturnURL
	}
	if request.ExpiresIn != nil {
		body["expiration"] = *request.ExpiresIn
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/v1/intention/", headers, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	clientSecret, ok := gateway.Text(response.Body, "/client_secret")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the intention has no client_secret")
	}
	checkoutBase, ok := config.Get("checkout_url")
	if !ok {
		checkoutBase = base(config) + "/unifiedcheckout/"
	}
	url := fmt.Sprintf("%s?publicKey=%s&clientSecret=%s", checkoutBase, signature.RFC3986(publicKey), signature.RFC3986(clientSecret))
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: firstText(response.Body, "/intention_order_id", "/id"),
		Status:            gateway.StatusPending,
		Action:            gateway.HostedSession(clientSecret, url, nil, &publicKey),
		Amount:            request.Amount,
		RawRequest:        http.Redact(body),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire reads the order's transaction.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	return inquireOrder(ctx, config, payment)
}

// Refund refunds the transaction.
func (*Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	return refundTransaction(ctx, config, payment, request, false)
}

// Void voids the transaction.
func (*Gateway) Void(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	return voidTransaction(ctx, config, payment, false)
}

// ParseWebhook verifies and reads a transaction callback.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	return parseTransactionCallback(config, request)
}

// VerifyReturn verifies a browser return's HMAC.
func (*Gateway) VerifyReturn(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	return parseReturn(config, request)
}

// Legacy is the Paymob Accept API driver.
type Legacy struct{ gateway.Base }

// NewLegacy is the `paymob_legacy` driver.
func NewLegacy() *Legacy { return &Legacy{gateway.Base{DriverName: "paymob_legacy"}} }

// ConfigKeys lists the driver's settings.
func (*Legacy) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"api_key", "hmac_secret"},
		Options:  []string{"integration_ids", "iframe_id", "base_url"},
		Required: []string{"api_key", "hmac_secret", "integration_ids"},
	}
}

// Capabilities are what the driver does.
func (*Legacy) Capabilities() gateway.Capabilities { return capabilities(true) }

func (*Legacy) pay(ctx context.Context, http *gateway.HTTP, config *gateway.DriverConfig, source map[string]any, token string) (*gateway.ProviderResponse, error) {
	response, err := http.PostJSON(ctx, base(config)+"/api/acceptance/payments/pay", nil,
		map[string]any{"source": source, "payment_token": token})
	if err != nil {
		return nil, err
	}
	return http.Ensure(response, errorFields)
}

// Checkout registers an order, gets a payment key and starts the method's payment.
func (l *Legacy) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	http := gateway.NewHTTP(config)
	method, ok := request.PrimaryMethod()
	if !ok {
		method = gateway.Card
	}
	ids, err := IntegrationIDs(config, []gateway.Method{method})
	if err != nil {
		return nil, err
	}
	if len(ids) == 0 {
		return nil, gateway.ErrNotConfigured(config.Name, "integration_ids")
	}
	integration := ids[0]
	token, err := authToken(ctx, http, config)
	if err != nil {
		return nil, err
	}
	bearer := []gateway.Header{{Name: "Authorization", Value: "Bearer " + token}}
	orderBody := map[string]any{
		"auth_token":        token,
		"delivery_needed":   false,
		"amount_cents":      request.Amount.Minor,
		"currency":          request.Amount.Currency.Code(),
		"merchant_order_id": request.Reference,
		"items":             items(request.ItemsOrTotal(), true),
	}
	order, err := http.PostJSON(ctx, base(config)+"/api/ecommerce/orders", bearer, orderBody)
	if err != nil {
		return nil, err
	}
	if order, err = http.Ensure(order, errorFields); err != nil {
		return nil, err
	}
	orderID, ok := gateway.Text(order.Body, "/id")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the order has no id")
	}
	expiration := uint64(3600)
	if request.ExpiresIn != nil {
		expiration = *request.ExpiresIn
	}
	keyBody := map[string]any{
		"auth_token":           token,
		"amount_cents":         request.Amount.Minor,
		"expiration":           expiration,
		"order_id":             orderID,
		"billing_data":         billingData(request),
		"currency":             request.Amount.Currency.Code(),
		"integration_id":       integration,
		"lock_order_when_paid": true,
	}
	key, err := http.PostJSON(ctx, base(config)+"/api/acceptance/payment_keys", bearer, keyBody)
	if err != nil {
		return nil, err
	}
	if key, err = http.Ensure(key, errorFields); err != nil {
		return nil, err
	}
	paymentToken, ok := gateway.Text(key.Body, "/token")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the payment key response has no token")
	}
	var action gateway.Action
	status := gateway.StatusPending
	var last any
	switch method.Type {
	case gateway.MethodWallet:
		phone, ok := request.OptionString("wallet_phone")
		if !ok {
			phone = request.Customer.Phone
		}
		if strings.TrimSpace(phone) == "" {
			return nil, gateway.ErrInvalidRequest("a wallet payment needs the customer's phone (or the `wallet_phone` option)")
		}
		pay, err := l.pay(ctx, http, config, map[string]any{"identifier": phone, "subtype": "WALLET"}, paymentToken)
		if err != nil {
			return nil, err
		}
		url, ok := gateway.FirstText(pay.Body, "/redirect_url", "/iframe_redirection_url")
		if !ok {
			return nil, gateway.ErrDecode(config.Name, "the wallet response has no redirect_url")
		}
		action, status, last = gateway.Redirect(url), gateway.StatusRequiresAction, pay.Body
	case gateway.MethodKiosk, gateway.MethodFawryReference:
		pay, err := l.pay(ctx, http, config, map[string]any{"identifier": "AGGREGATOR", "subtype": "AGGREGATOR"}, paymentToken)
		if err != nil {
			return nil, err
		}
		code, ok := gateway.FirstText(pay.Body, "/data/bill_reference", "/bill_reference")
		if !ok {
			return nil, gateway.ErrDecode(config.Name, "the kiosk response has no bill_reference")
		}
		action, last = gateway.ReferenceCode(code, "kiosk", nil, nil), pay.Body
	default:
		iframe, err := config.Require("iframe_id")
		if err != nil {
			return nil, err
		}
		action = gateway.Iframe(fmt.Sprintf("%s/api/acceptance/iframes/%s?payment_token=%s", base(config), iframe, paymentToken))
		last = key.Body
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &orderID,
		Status:            status,
		Action:            action,
		Amount:            request.Amount,
		RawRequest:        http.Redact(map[string]any{"order": orderBody, "payment_key": keyBody}),
		RawResponse:       http.Redact(map[string]any{"order": order.Body, "payment": last}),
	}, nil
}

// Inquire reads the order's transaction.
func (*Legacy) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	return inquireOrder(ctx, config, payment)
}

// Refund refunds the transaction.
func (*Legacy) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	return refundTransaction(ctx, config, payment, request, true)
}

// Void voids the transaction.
func (*Legacy) Void(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	return voidTransaction(ctx, config, payment, true)
}

// ParseWebhook verifies and reads a transaction callback.
func (*Legacy) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	return parseTransactionCallback(config, request)
}

// VerifyReturn verifies a browser return's HMAC.
func (*Legacy) VerifyReturn(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	return parseReturn(config, request)
}
