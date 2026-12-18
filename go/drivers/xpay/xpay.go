// Package xpay is the XPay (xpay.app) driver: hosted Checkout Sessions (cards, ValU, Fawry
// reference, Apple Pay), session inquiry, refunds, cancelling an uncaptured payment, and
// `XPay-Signature` webhooks.
//
// Credentials: `secret_key` (`sk_test_…` / `sk_live_…`, sent as `Authorization: Bearer`) and
// `webhook_secret` (the endpoint's `whsec_…` signing secret). Options: `base_url`
// (`https://api.xpay.app`), `api_version` (the `X-API-Version` header, default APIVersion),
// `webhook_tolerance` (seconds a webhook's signed timestamp may be off, default
// DefaultTolerance, `0` turns the check off).
//
// XPay has one host for test and live: the key decides (`sk_test_` or `sk_live_`). Webhook
// endpoints are registered in the XPay dashboard (or with `POST /webhook-endpoints`), not per
// payment. The signature covers the whole raw body and a timestamp, so a verified
// `checkout.session.*` event settles the payment directly. Amounts are in minor units
// (piasters for EGP).
package xpay

import (
	"context"
	"encoding/json"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

// SignatureHeader is the webhook signature header: `t=<unix seconds>,v1=<hex>`.
const SignatureHeader = "xpay-signature"

// APIVersion is the API version the driver is written against (sent as `X-API-Version`).
const APIVersion = "2026-12-10"

// DefaultTolerance is the replay window XPay's webhook docs ask receivers to enforce, in
// seconds.
const DefaultTolerance uint64 = 300

// ReturnSessionParam is the query parameter added to the return URL; XPay replaces the literal
// `{CHECKOUT_SESSION_ID}` with the session id.
const ReturnSessionParam = "session_id"

const host = "https://api.xpay.app"

func base(config *gateway.DriverConfig) string { return config.BaseURL(host, host) }

func headers(config *gateway.DriverConfig) ([]gateway.Header, error) {
	key, err := config.Secret("secret_key")
	if err != nil {
		return nil, err
	}
	return []gateway.Header{
		{Name: "Authorization", Value: "Bearer " + key},
		{Name: "X-API-Version", Value: config.GetOr("api_version", APIVersion)},
	}, nil
}

// SignedPayload is the string a webhook is signed over: `"{t}.{raw body}"`.
func SignedPayload(timestamp string, body []byte) []byte {
	payload := make([]byte, 0, len(timestamp)+1+len(body))
	payload = append(payload, timestamp...)
	payload = append(payload, '.')
	return append(payload, body...)
}

// SignatureHeaderFor is the `XPay-Signature` header for body signed at timestamp with secret.
func SignatureHeaderFor(secret string, timestamp int64, body []byte) string {
	t := strconv.FormatInt(timestamp, 10)
	return "t=" + t + ",v1=" + signature.HMACSHA256Hex([]byte(secret), SignedPayload(t, body))
}

func allDigits(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

// ParseSignatureHeader splits an `XPay-Signature` header into its timestamp and its `v1`
// signatures (several during a secret rotation). ok is false when either part is missing or the
// timestamp isn't digits.
func ParseSignatureHeader(header string) (timestamp string, signatures []string, ok bool) {
	found := false
	for _, part := range strings.Split(header, ",") {
		key, value, has := strings.Cut(strings.TrimSpace(part), "=")
		if !has {
			continue
		}
		switch {
		case key == "t" && value != "" && allDigits(value):
			timestamp, found = value, true
		case key == "v1" && value != "":
			signatures = append(signatures, strings.ToLower(value))
		}
	}
	if !found || len(signatures) == 0 {
		return "", nil, false
	}
	return timestamp, signatures, true
}

// MethodType is the XPay `paymentMethodTypes` value of a method: `card`, `fawry`, `valu` or
// `apple_pay`, the documented values (invalid_request for a method XPay doesn't offer).
func MethodType(method gateway.Method) (string, error) {
	switch method.Type {
	case gateway.MethodCard:
		return "card", nil
	case gateway.MethodFawryReference:
		return "fawry", nil
	case gateway.MethodBnpl:
		if method.Provider == "valu" || method.Provider == "any" {
			return "valu", nil
		}
	case gateway.MethodApplePay:
		return "apple_pay", nil
	case gateway.MethodOther:
		return method.Value, nil
	}
	return "", gateway.ErrInvalidRequest("XPay checkout sessions don't offer %s (card, fawry, valu, apple_pay)", method)
}

func methodOf(value string) gateway.Method {
	switch lower := strings.ToLower(value); lower {
	case "card":
		return gateway.Card
	case "fawry":
		return gateway.Simple(gateway.MethodFawryReference)
	case "valu":
		return gateway.Valu
	case "apple_pay":
		return gateway.Simple(gateway.MethodApplePay)
	default:
		return gateway.OtherMethod(lower)
	}
}

// SessionStatus is the status of a Checkout Session: `paymentStatus` says whether the money
// arrived, `status` whether the customer is done (`complete` + `unpaid` is a Fawry reference
// still to be paid).
func SessionStatus(status, paymentStatus string) gateway.Status {
	switch {
	case strings.ToLower(paymentStatus) == "paid":
		return gateway.StatusPaid
	case strings.ToLower(status) == "expired":
		return gateway.StatusExpired
	}
	return gateway.StatusPending
}

func textOr(value any, ptr string) string {
	t, _ := gateway.Text(value, ptr)
	return t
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

// integer is an integer JSON number at ptr.
func integer(value any, ptr string) (int64, bool) {
	v, _ := gateway.Pointer(value, ptr)
	n, ok := v.(json.Number)
	if !ok {
		return 0, false
	}
	i, err := n.Int64()
	return i, err == nil
}

func pointerOrNil(value any, ptr string) any {
	v, _ := gateway.Pointer(value, ptr)
	return v
}

// settledStatus is the status a session reports once its payment intent and latest charge are
// read: a `requires_capture` intent is authorised, a `canceled` one cancelled, and refunds come
// from the charge's `amountRefunded`.
func settledStatus(session any) gateway.Status {
	status := SessionStatus(textOr(session, "/status"), textOr(session, "/paymentStatus"))
	intent := pointerOrNil(session, "/paymentIntent")
	switch strings.ToLower(textOr(intent, "/status")) {
	// `2026-06-01` writes `UNCAPTURED`.
	case "requires_capture", "uncaptured":
		if status != gateway.StatusPaid {
			status = gateway.StatusAuthorized
		}
	case "canceled", "cancelled":
		if status != gateway.StatusPaid {
			status = gateway.StatusCancelled
		}
	}
	if status == gateway.StatusPaid {
		charge := pointerOrNil(intent, "/latestCharge")
		amount, _ := integer(charge, "/amount")
		refunded, _ := integer(charge, "/amountRefunded")
		if refunded > 0 {
			if amount > 0 && refunded >= amount {
				status = gateway.StatusRefunded
			} else {
				status = gateway.StatusPartiallyRefunded
			}
		}
	}
	return status
}

func currencyOf(value any, fallback gateway.Currency) gateway.Currency {
	if code, ok := gateway.Text(value, "/currency"); ok {
		if c, err := gateway.ParseCurrency(code); err == nil {
			return c
		}
	}
	return fallback
}

// sessionAmount is what the customer paid for the goods: `amountTotal` less a platform fee
// passed through to the customer (`totalDetails.amountPlatformFee`), in minor units.
func sessionAmount(session any, fallback gateway.Currency) *gateway.Money {
	total, ok := integer(session, "/amountTotal")
	if !ok {
		return nil
	}
	fee, _ := integer(session, "/totalDetails/amountPlatformFee")
	m := gateway.NewMoney(total-fee, currencyOf(session, fallback))
	return &m
}

func sessionMethod(session any) *gateway.Method {
	kind, ok := gateway.FirstText(session, "/paymentIntent/paymentMethod/type",
		"/paymentIntent/latestCharge/paymentMethodDetails/type")
	if !ok {
		return nil
	}
	m := methodOf(kind)
	return &m
}

func errorFields(body any) (string, string) {
	code, _ := gateway.FirstText(body, "/error/code", "/error/type")
	message, _ := gateway.FirstText(body, "/error/message", "/message")
	return code, message
}

func returnURLWithSession(url string) string {
	separator := "?"
	if strings.Contains(url, "?") {
		separator = "&"
	}
	return url + separator + ReturnSessionParam + "={CHECKOUT_SESSION_ID}"
}

func tolerance(config *gateway.DriverConfig) uint64 {
	if v, ok := config.Get("webhook_tolerance"); ok {
		if n, err := strconv.ParseUint(strings.TrimSpace(v), 10, 64); err == nil {
			return n
		}
	}
	return DefaultTolerance
}

// Gateway is the XPay driver.
type Gateway struct{ gateway.Base }

// New is the `xpay` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "xpay"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"secret_key", "webhook_secret"},
		Options:  []string{"base_url", "api_version", "webhook_tolerance"},
		Required: []string{"secret_key", "webhook_secret"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpVoid, gateway.OpWebhook},
		Methods:                []string{"card", "fawry_reference", "bnpl", "apple_pay"},
		SignatureCoversOutcome: true,
		SignedTimestamp:        true,
		PartialRefunds:         true,
		Currencies:             gateway.CurrencyFacts{},
	}
}

func truncate(s string, n int) string {
	r := []rune(s)
	if len(r) > n {
		r = r[:n]
	}
	return string(r)
}

// Checkout creates a hosted Checkout Session and redirects to it.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	hdrs, err := headers(config)
	if err != nil {
		return nil, err
	}
	currency := request.Amount.Currency.Code()
	var types []string
	for _, method := range request.Methods {
		kind, err := MethodType(method)
		if err != nil {
			return nil, err
		}
		seen := false
		for _, t := range types {
			if t == kind {
				seen = true
				break
			}
		}
		if !seen {
			types = append(types, kind)
		}
	}
	metadata := map[string]any{}
	for k, v := range request.Metadata {
		metadata[k] = v
	}
	metadata["reference"] = request.Reference
	afterCompletion := map[string]any{"type": "hosted_confirmation"}
	if request.ReturnURL != nil {
		afterCompletion = map[string]any{"type": "redirect",
			"redirect": map[string]any{"url": returnURLWithSession(*request.ReturnURL)}}
	}
	customer := request.Customer
	details := map[string]any{}
	if name := customer.FullName(); strings.TrimSpace(name) != "" {
		details["name"] = name
	}
	if customer.Email != "" {
		details["email"] = customer.Email
	}
	if customer.Phone != "" {
		details["phone"] = customer.Phone
	}
	lineItems := []any{}
	for _, item := range request.ItemsOrTotal() {
		lineItems = append(lineItems, map[string]any{
			"quantity": item.Quantity,
			"priceData": map[string]any{
				"currency":    currency,
				"unitAmount":  item.UnitPrice.Minor,
				"productData": map[string]any{"name": truncate(item.Name, 255)},
			},
		})
	}
	locale := "en"
	if request.Language == gateway.Arabic {
		locale = "ar"
	}
	body := map[string]any{
		"mode":            "payment",
		"uiMode":          "hosted",
		"currency":        currency,
		"lineItems":       lineItems,
		"afterCompletion": afterCompletion,
		"locale":          locale,
		"metadata":        metadata,
	}
	if len(details) > 0 {
		body["customerDetails"] = details
	}
	if customer.ID != nil {
		body["externalCustomerId"] = *customer.ID
	}
	if len(types) > 0 {
		body["paymentMethodTypes"] = types
	}
	if request.ExpiresIn != nil {
		// XPay's minimum is 30 minutes.
		minutes := *request.ExpiresIn / 60
		if *request.ExpiresIn%60 != 0 {
			minutes++
		}
		body["expiresAfterMinutes"] = max(minutes, 30)
	}
	if request.IdempotencyKey != nil {
		hdrs = append(hdrs, gateway.Header{Name: "Idempotency-Key", Value: *request.IdempotencyKey})
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/checkout/sessions", hdrs, body)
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
	url, ok := gateway.Text(response.Body, "/url")
	if !ok {
		return nil, gateway.ErrDecode(config.Name, "the session has no url")
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: &session,
		Status:            gateway.StatusPending,
		Action:            gateway.Redirect(url),
		Amount:            request.Amount,
		RawRequest:        http.Redact(body),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire reads the Checkout Session.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	sessionID, err := payment.RequireProviderReference(config.Name)
	if err != nil {
		return nil, err
	}
	hdrs, err := headers(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	response, err := http.Get(ctx, base(config)+"/checkout/sessions/"+sessionID, hdrs, nil)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	session := response.Body
	rawStatus := textOr(session, "/status") + ":" + textOr(session, "/paymentStatus")
	inquiry := gateway.NewInquiry(settledStatus(session), rawStatus)
	inquiry.Reference = text(session, "/metadata/reference")
	if inquiry.Reference == nil {
		inquiry.Reference = &payment.Reference
	}
	inquiry.ProviderReference = &sessionID
	inquiry.TransactionID = firstText(session, "/paymentIntentId", "/paymentIntent/id")
	inquiry.Amount = sessionAmount(session, payment.Amount.Currency)
	inquiry.Method = sessionMethod(session)
	inquiry.Raw = http.Redact(response.Body)
	return inquiry, nil
}

// Refund refunds part or all of the payment intent.
func (*Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	intent, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	body := map[string]any{
		"paymentIntentId": intent,
		"amount":          request.Amount.Minor,
		"reason":          "requested_by_customer",
		"metadata":        map[string]any{"reference": payment.Reference, "refund": request.RefundReference},
	}
	if request.Reason != nil {
		body["description"] = truncate(*request.Reason, 500)
	}
	hdrs, err := headers(config)
	if err != nil {
		return nil, err
	}
	hdrs = append(hdrs, gateway.Header{Name: "Idempotency-Key", Value: request.RefundReference})
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/refunds", hdrs, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	status := gateway.OperationPending
	switch strings.ToLower(textOr(response.Body, "/status")) {
	case "succeeded":
		status = gateway.OperationSucceeded
	case "failed", "canceled", "cancelled":
		status = gateway.OperationFailed
	}
	return &gateway.OperationResult{Status: status, ProviderID: text(response.Body, "/id"),
		Amount: request.Amount, Raw: http.Redact(response.Body)}, nil
}

// Void cancels an uncaptured payment intent.
func (*Gateway) Void(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	intent, err := payment.RequireTransactionID(config.Name)
	if err != nil {
		return nil, err
	}
	hdrs, err := headers(config)
	if err != nil {
		return nil, err
	}
	http := gateway.NewHTTP(config)
	body := map[string]any{"cancellationReason": "requested_by_customer"}
	response, err := http.PostJSON(ctx, base(config)+"/payment-intents/"+intent+"/cancel", hdrs, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	status := gateway.OperationFailed
	switch strings.ToLower(textOr(response.Body, "/status")) {
	case "canceled", "cancelled":
		status = gateway.OperationSucceeded
	case "processing":
		status = gateway.OperationPending
	}
	return &gateway.OperationResult{Status: status, ProviderID: text(response.Body, "/id"),
		Amount: payment.Amount, Raw: http.Redact(response.Body)}, nil
}

// ParseWebhook verifies the `XPay-Signature` header (timestamp and HMAC of the raw body) and
// normalises the event.
func (*Gateway) ParseWebhook(ctx context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	secret, err := config.Secret("webhook_secret")
	if err != nil {
		return nil, err
	}
	header, ok := request.Header(SignatureHeader)
	if !ok || strings.TrimSpace(header) == "" {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	timestamp, signatures, ok := ParseSignatureHeader(header)
	if !ok {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	expected := signature.HMACSHA256Hex([]byte(secret), SignedPayload(timestamp, request.Body))
	matched := false
	for _, candidate := range signatures {
		if signature.HexEq(expected, candidate) {
			matched = true
			break
		}
	}
	if !matched {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	signedAt, err := strconv.ParseInt(timestamp, 10, 64)
	if err != nil {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	if window := tolerance(config); window > 0 {
		now := gateway.Now(ctx).Unix()
		var diff uint64
		if now >= signedAt {
			diff = uint64(now - signedAt)
		} else {
			diff = uint64(signedAt - now)
		}
		if diff > window {
			return nil, gateway.ErrStaleCallback(config.Driver)
		}
	}

	event, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	id := textOr(event, "/id")
	kindName := textOr(event, "/type")
	object := pointerOrNil(event, "/data/object")
	fallback := gateway.EGP
	kind, status := gateway.WebhookPayment, gateway.StatusPending
	switch {
	case kindName == "checkout.session.completed" || kindName == "checkout.session.async_payment_succeeded":
		status = settledStatus(object)
	case kindName == "checkout.session.async_payment_failed":
		status = gateway.StatusFailed
	case kindName == "checkout.session.expired":
		status = gateway.StatusExpired
	case kindName == "payment_intent.canceled":
		status = gateway.StatusCancelled
	case kindName == "charge.refunded":
		amount, _ := integer(object, "/amount")
		refunded, _ := integer(object, "/amountRefunded")
		kind, status = gateway.WebhookRefund, gateway.StatusPartiallyRefunded
		if amount > 0 && refunded >= amount {
			status = gateway.StatusRefunded
		}
	case strings.HasPrefix(kindName, "refund."):
		// A refund that failed or is still in flight leaves the payment as it was.
		kind, status = gateway.WebhookRefund, gateway.StatusPaid
	}
	// Everything else (a failed attempt the customer may retry, customer and catalog events)
	// changes nothing.
	parsed := gateway.NewWebhookEvent(config.Name, status, kindName, id)
	if id == "" {
		parsed.EventKey = kindName + ":" + strconv.FormatInt(signedAt, 10)
	}
	parsed.Kind = kind
	parsed.SignedAt = &signedAt
	switch textOr(object, "/object") {
	case "checkout.session":
		parsed.Reference = text(object, "/metadata/reference")
		parsed.ProviderReference = text(object, "/id")
		parsed.TransactionID = firstText(object, "/paymentIntentId", "/paymentIntent/id")
		parsed.Amount = sessionAmount(object, fallback)
		parsed.Method = sessionMethod(object)
	case "payment_intent":
		parsed.Reference = text(object, "/metadata/reference")
		parsed.ProviderReference = text(object, "/checkoutSessionId")
		parsed.TransactionID = text(object, "/id")
	case "charge":
		parsed.TransactionID = text(object, "/paymentIntentId")
		if kind == gateway.WebhookRefund {
			if minor, ok := integer(object, "/amountRefunded"); ok {
				m := gateway.NewMoney(minor, currencyOf(object, fallback))
				parsed.Amount = &m
			}
		}
	case "refund":
		parsed.TransactionID = text(object, "/paymentIntentId")
	}
	parsed.Raw = gateway.RedactedValue(event, config.SecretValues())
	return parsed, nil
}

// VerifyReturn reads the session id from the return; XPay signs nothing on the return, it only
// says which session to ask about.
func (*Gateway) VerifyReturn(_ context.Context, _ *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	fields := request.Fields()
	out := &gateway.ReturnOutcome{}
	if id, ok := fields[ReturnSessionParam]; ok && id != "" && !strings.Contains(id, "{") {
		out.ProviderReference = &id
	}
	return out, nil
}
