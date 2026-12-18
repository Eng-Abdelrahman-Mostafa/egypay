// Package fawry is the FawryPay driver: reference codes paid at Fawry outlets (`PayAtFawry`),
// wallet request-to-pay (`MWALLET`), valU, the hosted checkout for cards and everything else,
// status v2, refunds, cancelling unpaid references and the V2 server notification.
//
// Credentials: `secure_key`. Options: `merchant_code`, `base_url`
// (`https://atfawry.fawrystaging.com` / `https://www.atfawry.com`, the server APIs),
// `checkout_base_url` (`https://atfawry.fawrystaging.com` / `https://atfawry.com`, the hosted
// checkout; defaults to `base_url` when that is set), `charge_path`, `checkout_init_path`.
//
// Fawry signs with plain SHA-256 over the concatenated fields followed by the secure key.
package fawry

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"sort"
	"strconv"
	"strings"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

func base(config *gateway.DriverConfig) string {
	return config.BaseURL("https://atfawry.fawrystaging.com", "https://www.atfawry.com")
}

// checkoutBase is the hosted checkout's host. Fawry's docs give production as
// `https://atfawry.com` (no `www`) for `/fawrypay-api/api/payments/init` and the
// `/atfawry/plugin/` page.
func checkoutBase(config *gateway.DriverConfig) string {
	if u, ok := config.Get("checkout_base_url"); ok {
		return strings.TrimRight(u, "/")
	}
	return config.BaseURL("https://atfawry.fawrystaging.com", "https://atfawry.com")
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

func sign(parts []string, secureKey string) string {
	return signature.SHA256Hex([]byte(strings.Join(parts, "") + secureKey))
}

// StatusOf normalises a Fawry order status (any letter case).
func StatusOf(raw string) gateway.Status {
	switch asciiUpper(raw) {
	case "PAID", "DELIVERED":
		return gateway.StatusPaid
	case "CANCELED", "CANCELLED":
		return gateway.StatusCancelled
	case "REFUNDED":
		return gateway.StatusRefunded
	case "PARTIAL_REFUNDED", "PARTIALLY_REFUNDED":
		return gateway.StatusPartiallyRefunded
	case "EXPIRED":
		return gateway.StatusExpired
	case "FAILED":
		return gateway.StatusFailed
	}
	return gateway.StatusPending
}

// twoDP is a decimal amount as Fawry signs it: exactly two digits after the point.
func twoDP(value any, ok bool) string {
	if !ok {
		return ""
	}
	m, err := gateway.MoneyFromJSONMajor(value, gateway.EGP)
	if err != nil {
		return ""
	}
	return m.Decimal()
}

func field(payload any, key string) (any, bool) {
	obj, ok := payload.(map[string]any)
	if !ok {
		return nil, false
	}
	v, ok := obj[key]
	return v, ok
}

func textOr(value any, pointer string) string {
	t, _ := gateway.Text(value, pointer)
	return t
}

// NotificationString is the string a V2 server notification is signed over (without the
// secure key).
func NotificationString(payload any) string {
	payment, paymentOK := field(payload, "paymentAmount")
	order, orderOK := field(payload, "orderAmount")
	return textOr(payload, "/fawryRefNumber") +
		textOr(payload, "/merchantRefNumber") +
		twoDP(payment, paymentOK) +
		twoDP(order, orderOK) +
		textOr(payload, "/orderStatus") +
		textOr(payload, "/paymentMethod") +
		textOr(payload, "/paymentRefrenceNumber")
}

func methodOf(raw string) *gateway.Method {
	var m gateway.Method
	switch asciiUpper(raw) {
	case "PAYATFAWRY":
		m = gateway.Simple(gateway.MethodFawryReference)
	case "CARD":
		m = gateway.Card
	case "MWALLET":
		m = gateway.Wallet("any")
	case "VALU":
		m = gateway.Valu
	default:
		m = gateway.OtherMethod(asciiLower(asciiUpper(raw)))
	}
	return &m
}

func errorFields(body any) (string, string) {
	code, _ := gateway.FirstText(body, "/statusCode", "/code")
	message, _ := gateway.FirstText(body, "/statusDescription", "/description", "/message")
	return code, message
}

func language(l gateway.Language) string {
	if l == gateway.Arabic {
		return "ar-eg"
	}
	return "en-gb"
}

func chargeItems(items []gateway.Item) []any {
	out := make([]any, 0, len(items))
	for _, item := range items {
		description := item.Name
		if item.Description != nil {
			description = *item.Description
		}
		out = append(out, map[string]any{
			"itemId":      item.ID,
			"description": description,
			"price":       item.UnitPrice.Decimal(),
			"quantity":    item.Quantity,
		})
	}
	return out
}

// CheckoutString is the hosted-checkout signature string (without the secure key): merchant
// code, reference, customer profile id, return URL, then `itemId + quantity + price` for each
// item sorted by id.
func CheckoutString(merchantCode, reference, profile, returnURL string, items []gateway.Item) string {
	sorted := append([]gateway.Item(nil), items...)
	sort.SliceStable(sorted, func(i, j int) bool { return sorted[i].ID < sorted[j].ID })
	var b strings.Builder
	b.WriteString(merchantCode + reference + profile + returnURL)
	for _, item := range sorted {
		b.WriteString(item.ID)
		b.WriteString(strconv.FormatUint(uint64(item.Quantity), 10))
		b.WriteString(item.UnitPrice.Decimal())
	}
	return b.String()
}

func credentials(config *gateway.DriverConfig) (string, string, error) {
	key, err := config.Secret("secure_key")
	if err != nil {
		return "", "", err
	}
	merchant, err := config.Require("merchant_code")
	if err != nil {
		return "", "", err
	}
	return key, merchant, nil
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

// Gateway is the Fawry driver.
type Gateway struct{ gateway.Base }

// New is the `fawry` driver.
func New() *Gateway { return &Gateway{gateway.Base{DriverName: "fawry"}} }

// ConfigKeys lists the driver's settings.
func (*Gateway) ConfigKeys() gateway.ConfigKeys {
	return gateway.ConfigKeys{
		Secrets:  []string{"secure_key"},
		Options:  []string{"merchant_code", "base_url", "checkout_base_url", "charge_path", "checkout_init_path"},
		Required: []string{"secure_key", "merchant_code"},
	}
}

// Capabilities are what the driver does.
func (*Gateway) Capabilities() gateway.Capabilities {
	return gateway.Capabilities{
		Operations: []gateway.Operation{gateway.OpCheckout, gateway.OpInquire, gateway.OpRefund,
			gateway.OpCancel, gateway.OpWebhook},
		Methods:                []string{"fawry_reference", "card", "wallet", "bnpl"},
		SignatureCoversOutcome: true,
		PartialRefunds:         true,
		Currencies:             gateway.NewCurrencyFacts(),
	}
}

// Checkout charges a reference code, wallet or valU payment through the server API, or opens
// the hosted checkout for everything else.
func (*Gateway) Checkout(ctx context.Context, config *gateway.DriverConfig, request *gateway.CheckoutRequest) (*gateway.Checkout, error) {
	key, merchant, err := credentials(config)
	if err != nil {
		return nil, err
	}
	profile := ""
	if request.Customer.ID != nil {
		profile = *request.Customer.ID
	}
	items := request.ItemsOrTotal()
	http := gateway.NewHTTP(config)
	var expiry *int64
	if request.ExpiresIn != nil {
		seconds := int64(0)
		if *request.ExpiresIn <= uint64(1<<63-1) {
			seconds = int64(*request.ExpiresIn)
		}
		v := gateway.Now(ctx).UnixMilli() + seconds*1000
		expiry = &v
	}

	method := ""
	if primary, ok := request.PrimaryMethod(); ok {
		switch {
		case primary.Type == gateway.MethodFawryReference:
			method = "PAYATFAWRY"
		case primary.Type == gateway.MethodWallet:
			method = "MWALLET"
		case primary.Type == gateway.MethodBnpl && primary.Provider == "valu":
			method = "VALU"
		}
	}

	if method != "" {
		amount := request.Amount.Decimal()
		extra := ""
		switch method {
		case "MWALLET":
			if phone, ok := request.OptionString("wallet_phone"); ok {
				extra = phone
			} else if request.Customer.Phone != "" {
				extra = request.Customer.Phone
			} else {
				return nil, gateway.ErrInvalidRequest("a Fawry wallet payment needs the customer's phone")
			}
		case "VALU":
			code, ok := request.OptionString("valu_customer_code")
			if !ok {
				return nil, gateway.ErrInvalidRequest("a Fawry valU payment needs the `valu_customer_code` option")
			}
			extra = code
		}
		sig := sign([]string{merchant, request.Reference, profile, method, amount, extra}, key)
		body := map[string]any{
			"merchantCode":      merchant,
			"merchantRefNum":    request.Reference,
			"customerProfileId": profile,
			"customerName":      request.Customer.FullName(),
			"customerMobile":    request.Customer.Phone,
			"customerEmail":     request.Customer.Email,
			"paymentMethod":     method,
			"amount":            amount,
			"currencyCode":      request.Amount.Currency.Code(),
			"language":          language(request.Language),
			"description":       request.DescriptionOr(request.Reference),
			"chargeItems":       chargeItems(items),
			"signature":         sig,
		}
		switch method {
		case "MWALLET":
			body["debitMobileWalletNo"] = extra
		case "VALU":
			body["valuCustomerCode"] = extra
		}
		if expiry != nil {
			body["paymentExpiry"] = *expiry
		}
		if request.WebhookURL != nil {
			body["orderWebHookUrl"] = *request.WebhookURL
		}
		path := config.GetOr("charge_path", "/ECommerceWeb/Fawry/payments/charge")
		response, err := http.PostJSON(ctx, base(config)+path, nil, body)
		if err != nil {
			return nil, err
		}
		if response, err = http.Ensure(response, errorFields); err != nil {
			return nil, err
		}
		if code, ok := gateway.Text(response.Body, "/statusCode"); ok && code != "200" {
			return nil, http.ProviderError(response, errorFields)
		}
		referenceNumber := textPtr(response.Body, "/referenceNumber")
		var action gateway.Action
		switch method {
		case "PAYATFAWRY":
			if referenceNumber == nil {
				return nil, gateway.ErrDecode(config.Name, "the charge has no referenceNumber")
			}
			action = gateway.ReferenceCode(*referenceNumber, "fawry",
				firstTextPtr(response.Body, "/expirationTime", "/paymentExpiry"), nil)
		case "MWALLET":
			var qr *string
			if t, ok := gateway.Text(response.Body, "/walletQr"); ok {
				if !strings.HasPrefix(t, "data:") {
					t = "data:image/png;base64," + t
				}
				qr = &t
			}
			action = gateway.AwaitApproval("wallet", qr)
		default:
			action = gateway.AwaitApproval("valu", nil)
		}
		status := gateway.StatusRequiresAction
		if method == "PAYATFAWRY" {
			status = gateway.StatusPending
		}
		return &gateway.Checkout{
			Provider:          config.Name,
			Reference:         request.Reference,
			ProviderReference: referenceNumber,
			Status:            status,
			Action:            action,
			Amount:            request.Amount,
			RawRequest:        http.Redact(body),
			RawResponse:       http.Redact(response.Body),
		}, nil
	}

	// Hosted checkout: cards, and every method the merchant enabled.
	if request.ReturnURL == nil {
		return nil, gateway.ErrInvalidRequest("the Fawry hosted checkout needs a return URL")
	}
	returnURL := *request.ReturnURL
	sig := signature.SHA256Hex([]byte(CheckoutString(merchant, request.Reference, profile, returnURL, items) + key))
	body := map[string]any{
		"merchantCode":           merchant,
		"merchantRefNum":         request.Reference,
		"customerMobile":         request.Customer.Phone,
		"customerEmail":          request.Customer.Email,
		"customerName":           request.Customer.FullName(),
		"customerProfileId":      profile,
		"language":               language(request.Language),
		"chargeItems":            chargeItems(items),
		"returnUrl":              returnURL,
		"authCaptureModePayment": false,
		"signature":              sig,
	}
	if primary, ok := request.PrimaryMethod(); ok && (primary.Type == gateway.MethodCard || primary.Type == gateway.MethodMeeza) {
		body["paymentMethod"] = "CARD"
	}
	if expiry != nil {
		body["paymentExpiry"] = *expiry
	}
	if request.WebhookURL != nil {
		body["orderWebHookUrl"] = *request.WebhookURL
	}
	path := config.GetOr("checkout_init_path", "/fawrypay-api/api/payments/init")
	response, err := http.PostJSON(ctx, checkoutBase(config)+path, nil, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	var answer string
	switch v := response.Body.(type) {
	case string:
		answer = strings.Trim(strings.TrimSpace(v), `"`)
	case json.Number:
		answer = gateway.NumberText(v)
	default:
		answer, _ = gateway.FirstText(v, "/paymentId", "/payment-id", "/url")
	}
	if answer == "" {
		return nil, gateway.ErrDecode(config.Name, "the checkout init response has no payment id")
	}
	var link string
	var paymentID *string
	if strings.HasPrefix(answer, "http") {
		link = answer
		if u, err := url.Parse(answer); err == nil {
			if values := u.Query()["payment-id"]; len(values) > 0 {
				id := values[0]
				paymentID = &id
			}
		}
	} else {
		link = fmt.Sprintf("%s/atfawry/plugin/?payment-id=%s&locale=%s&mode=SEPARATED",
			checkoutBase(config), answer, string(request.Language))
		id := answer
		paymentID = &id
	}
	return &gateway.Checkout{
		Provider:          config.Name,
		Reference:         request.Reference,
		ProviderReference: paymentID,
		Status:            gateway.StatusPending,
		Action:            gateway.Redirect(link),
		Amount:            request.Amount,
		RawRequest:        http.Redact(body),
		RawResponse:       http.Redact(response.Body),
	}, nil
}

// Inquire reads the payment with status v2.
func (*Gateway) Inquire(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.Inquiry, error) {
	key, merchant, err := credentials(config)
	if err != nil {
		return nil, err
	}
	sig := sign([]string{merchant, payment.Reference}, key)
	http := gateway.NewHTTP(config)
	response, err := http.Get(ctx, base(config)+"/ECommerceWeb/Fawry/payments/status/v2", nil, []gateway.QueryPair{
		{Name: "merchantCode", Value: merchant},
		{Name: "merchantRefNumber", Value: payment.Reference},
		{Name: "signature", Value: sig},
	})
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	body := response.Body
	rawStatus, ok := gateway.Text(body, "/orderStatus")
	if !ok {
		rawStatus = "UNKNOWN"
	}
	inquiry := gateway.NewInquiry(StatusOf(rawStatus), rawStatus)
	inquiry.Reference = textPtr(body, "/merchantRefNumber")
	if inquiry.Reference == nil {
		inquiry.Reference = gateway.Ptr(payment.Reference)
	}
	inquiry.ProviderReference = textPtr(body, "/fawryRefNumber")
	inquiry.TransactionID = textPtr(body, "/fawryRefNumber")
	inquiry.Amount = majorOf(body, "orderAmount", payment.Amount.Currency)
	inquiry.Refunded = majorOf(body, "refundedAmount", payment.Amount.Currency)
	if m, ok := gateway.Text(body, "/paymentMethod"); ok {
		inquiry.Method = methodOf(m)
	}
	inquiry.Raw = http.Redact(body)
	return inquiry, nil
}

func majorOf(body any, key string, currency gateway.Currency) *gateway.Money {
	v, ok := field(body, key)
	if !ok {
		return nil
	}
	m, err := gateway.MoneyFromJSONMajor(v, currency)
	if err != nil {
		return nil
	}
	return &m
}

func fawryReference(payment *gateway.PaymentRef, message string) (string, error) {
	if payment.TransactionID != nil {
		return *payment.TransactionID, nil
	}
	if payment.ProviderReference != nil {
		return *payment.ProviderReference, nil
	}
	return "", gateway.ErrInvalidRequest("%s", message)
}

func succeeded(body any) gateway.OperationStatus {
	if code, ok := gateway.Text(body, "/statusCode"); ok && code != "200" {
		return gateway.OperationFailed
	}
	return gateway.OperationSucceeded
}

// Refund refunds part or all of a paid reference.
func (*Gateway) Refund(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef, request *gateway.RefundRequest) (*gateway.OperationResult, error) {
	key, merchant, err := credentials(config)
	if err != nil {
		return nil, err
	}
	referenceNumber, err := fawryReference(payment, "a Fawry refund needs the Fawry reference number")
	if err != nil {
		return nil, err
	}
	amount := request.Amount.Decimal()
	reason := ""
	if request.Reason != nil {
		reason = *request.Reason
	}
	body := map[string]any{
		"merchantCode":    merchant,
		"referenceNumber": referenceNumber,
		"refundAmount":    amount,
		"reason":          reason,
		"signature":       sign([]string{merchant, referenceNumber, amount, reason}, key),
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/ECommerceWeb/Fawry/payments/refund", nil, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return &gateway.OperationResult{
		Status:     succeeded(response.Body),
		ProviderID: &referenceNumber,
		Amount:     request.Amount,
		Raw:        http.Redact(response.Body),
	}, nil
}

// Cancel cancels an unpaid reference.
func (*Gateway) Cancel(ctx context.Context, config *gateway.DriverConfig, payment *gateway.PaymentRef) (*gateway.OperationResult, error) {
	key, merchant, err := credentials(config)
	if err != nil {
		return nil, err
	}
	order, err := fawryReference(payment, "cancelling needs the Fawry reference number")
	if err != nil {
		return nil, err
	}
	lang := "ar-eg"
	body := map[string]any{
		"merchantAccount": merchant,
		"orderRefNo":      order,
		"lang":            lang,
		"signature":       sign([]string{merchant, order, lang}, key),
	}
	http := gateway.NewHTTP(config)
	response, err := http.PostJSON(ctx, base(config)+"/ECommerceWeb/api/orders/cancel-unpaid-order", nil, body)
	if err != nil {
		return nil, err
	}
	if response, err = http.Ensure(response, errorFields); err != nil {
		return nil, err
	}
	return &gateway.OperationResult{
		Status:     succeeded(response.Body),
		ProviderID: &order,
		Amount:     payment.Amount,
		Raw:        http.Redact(response.Body),
	}, nil
}

// ParseWebhook verifies and reads a V2 server notification.
func (*Gateway) ParseWebhook(_ context.Context, config *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.WebhookEvent, error) {
	key, err := config.Secret("secure_key")
	if err != nil {
		return nil, err
	}
	payload, err := request.JSON(config.Name)
	if err != nil {
		return nil, err
	}
	received, ok := gateway.Text(payload, "/messageSignature")
	if !ok {
		return nil, gateway.ErrMissingSignature(config.Name)
	}
	expected := signature.SHA256Hex([]byte(NotificationString(payload) + key))
	if !signature.HexEq(expected, received) {
		return nil, gateway.ErrInvalidSignature(config.Name)
	}
	rawStatus := textOr(payload, "/orderStatus")
	status := StatusOf(rawStatus)
	fawryRef := textOr(payload, "/fawryRefNumber")
	event := gateway.NewWebhookEvent(config.Name, status, rawStatus, fawryRef+":"+asciiUpper(rawStatus))
	switch status {
	case gateway.StatusRefunded, gateway.StatusPartiallyRefunded:
		event.Kind = gateway.WebhookRefund
	default:
		event.Kind = gateway.WebhookPayment
	}
	event.Reference = textPtr(payload, "/merchantRefNumber")
	event.ProviderReference = gateway.StrPtr(fawryRef)
	event.TransactionID = event.ProviderReference
	event.Amount = majorOf(payload, "orderAmount", gateway.EGP)
	if m, ok := gateway.Text(payload, "/paymentMethod"); ok {
		event.Method = methodOf(m)
	}
	event.Raw = gateway.RedactedValue(payload, config.SecretValues())
	return event, nil
}

// VerifyReturn reads a browser return (Fawry doesn't sign returns).
func (*Gateway) VerifyReturn(_ context.Context, _ *gateway.DriverConfig, request *gateway.IncomingRequest) (*gateway.ReturnOutcome, error) {
	fields := request.Fields()
	out := &gateway.ReturnOutcome{}
	if v, ok := fields["merchantRefNumber"]; ok {
		out.Reference = &v
	} else if v, ok := fields["merchantRefNum"]; ok {
		out.Reference = &v
	}
	if v, ok := fields["referenceNumber"]; ok {
		out.ProviderReference = &v
	}
	return out, nil
}
