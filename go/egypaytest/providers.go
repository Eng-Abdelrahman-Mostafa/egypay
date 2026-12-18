package egypaytest

import (
	"context"
	"encoding/json"
	"io/fs"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fake"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fawaterak"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/fawry"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/geidea"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/kashier"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/myfatoorah"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/opay"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paymob"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paysky"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paytabs"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/stripe"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/xpay"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/spec"
	"github.com/eng-abdelrahman-mostafa/egypay/go/signature"
)

// Fixtures maps each recorded provider fixture to the URL pattern it answers in FakeProvider
// (`*` is any run of characters); "" for fixtures answered by hand, such as webhook bodies. More
// specific patterns come first: the first matching pattern answers.
var Fixtures = [][2]string{
	{"paymob/auth_tokens.json", "*/api/auth/tokens"},
	{"paymob/intention.json", "*/v1/intention/"},
	{"paymob/transaction_inquiry.json", "*/api/ecommerce/orders/transaction_inquiry"},
	{"paymob/orders.json", "*/api/ecommerce/orders"},
	{"paymob/payment_keys.json", "*/api/acceptance/payment_keys"},
	{"paymob/pay.json", "*/api/acceptance/payments/pay"},
	{"paymob/refund.json", "*/api/acceptance/void_refund/refund"},
	{"paymob/void.json", "*/api/acceptance/void_refund/void"},
	{"paymob/webhook_paid.json", ""},
	{"fawry/charge.json", "*/ECommerceWeb/Fawry/payments/charge"},
	{"fawry/status.json", "*/ECommerceWeb/Fawry/payments/status/v2*"},
	{"fawry/refund.json", "*/ECommerceWeb/Fawry/payments/refund"},
	{"fawry/cancel.json", "*/ECommerceWeb/api/orders/cancel-unpaid-order"},
	{"fawry/init.json", "*/fawrypay-api/api/payments/init"},
	{"fawry/webhook_paid.json", ""},
	{"kashier/session_payment.json", "*/v3/payment/sessions/*/payment"},
	{"kashier/session.json", "*/v3/payment/sessions"},
	{"kashier/refund.json", "*/v3/orders/*"},
	{"kashier/pay_with_token.json", "*/v3/orders"},
	{"kashier/transactions.json", "*/v2/aggregator/transactions*"},
	{"kashier/cards_customer.json", "*/v3/cards/customer*"},
	{"kashier/webhook_paid.json", ""},
	{"geidea/session.json", "*/payment-intent/api/v2/direct/session"},
	{"geidea/order.json", "*/pgw/api/v1/direct/order/*"},
	{"geidea/refund.json", "*/pgw/api/v2/direct/refund"},
	{"geidea/void.json", "*/pgw/api/v3/direct/void"},
	{"geidea/cancel.json", "*/pgw/api/v1/direct/cancel"},
	{"geidea/webhook_paid.json", ""},
	{"paysky/filter_transactions.json", "*/FilterTransactions*"},
	{"paysky/webhook_paid.json", ""},
	{"opay/create.json", "*/api/v1/international/cashier/create"},
	{"opay/status.json", "*/api/v1/international/cashier/status"},
	{"opay/refund.json", "*/api/v1/international/payment/refund/create"},
	{"opay/webhook_paid.json", ""},
	{"fawaterak/invoice_init_pay.json", "*/api/v2/invoiceInitPay"},
	{"fawaterak/invoice_data.json", "*/api/v2/getInvoiceData/*"},
	{"fawaterak/webhook_paid.json", ""},
	{"paytabs/request.json", "*/payment/request"},
	{"paytabs/query.json", "*/payment/query"},
	{"paytabs/follow_up.json", ""},
	{"paytabs/webhook_paid.json", ""},
	{"xpay/checkout_session_paid.json", "*/checkout/sessions/*"},
	{"xpay/checkout_session.json", "*/checkout/sessions"},
	{"xpay/refund.json", "*/refunds"},
	{"xpay/cancel.json", "*/payment-intents/*/cancel"},
	{"xpay/webhook_paid.json", ""},
	{"myfatoorah/payment.json", "*/v3/payments"},
	{"myfatoorah/invoice.json", "*/v3/invoices/*"},
	{"myfatoorah/refund.json", "*/v3/refunds"},
	{"myfatoorah/initiate_payment.json", "*/v2/InitiatePayment"},
	{"myfatoorah/refund_status.json", "*/v2/GetRefundStatus"},
	{"myfatoorah/webhook_paid.json", ""},
	{"myfatoorah/webhook_refund.json", ""},
	{"stripe/payment_intent_cancel.json", "*/v1/payment_intents/*/cancel"},
	{"stripe/payment_intent.json", "*/v1/payment_intents"},
	{"stripe/checkout_session_paid.json", "*/v1/checkout/sessions/*"},
	{"stripe/checkout_session.json", "*/v1/checkout/sessions"},
	{"stripe/refund.json", "*/v1/refunds"},
	{"stripe/webhook_paid.json", ""},
	{"stripe/webhook_dispute.json", ""},
	{"paypal/oauth_token.json", "*/v1/oauth2/token"},
	{"paypal/order_capture.json", "*/v2/checkout/orders/*/capture"},
	{"paypal/order.json", "*/v2/checkout/orders/*"},
	{"paypal/order_create.json", "*/v2/checkout/orders"},
	{"paypal/refund.json", "*/v2/payments/captures/*/refund"},
}

// Fixture is a recorded fixture by path ("paymob/intention.json"), parsed (nil when missing).
func Fixture(path string) any {
	data, err := fs.ReadFile(spec.Files, "fixtures/"+path)
	if err != nil {
		return nil
	}
	value, err := gateway.DecodeJSON(data)
	if err != nil {
		return nil
	}
	return value
}

// Provider answers provider requests from recorded fixtures; any other request fails. Use it as
// the transport of the context the payments run with (gateway.WithTransport).
type Provider struct {
	mu        sync.Mutex
	responses []providerResponse
	sent      []*gateway.OutgoingRequest
}

type providerResponse struct {
	pattern *regexp.Regexp
	status  int
	body    []byte
}

func urlPattern(pattern string) *regexp.Regexp {
	parts := strings.Split(pattern, "*")
	for i, p := range parts {
		parts[i] = regexp.QuoteMeta(p)
	}
	return regexp.MustCompile("^" + strings.Join(parts, ".*") + "$")
}

// FakeProvider answers driver's API with its recorded fixtures (paymob_legacy answers from the
// paymob fixtures).
func FakeProvider(driver string) *Provider {
	folder := driver
	if driver == "paymob_legacy" {
		folder = "paymob"
	}
	p := &Provider{}
	for _, f := range Fixtures {
		if f[1] == "" || !strings.HasPrefix(f[0], folder+"/") {
			continue
		}
		p.Respond(f[1], gateway.MustJSON(Fixture(f[0])))
	}
	return p
}

// Respond answers requests whose URL matches pattern with body (status 200).
func (p *Provider) Respond(pattern string, body []byte) *Provider {
	return p.RespondStatus(pattern, 200, body)
}

// RespondStatus answers requests whose URL matches pattern with status and body.
func (p *Provider) RespondStatus(pattern string, status int, body []byte) *Provider {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.responses = append(p.responses, providerResponse{urlPattern(pattern), status, body})
	return p
}

// Send implements gateway.Transport.
func (p *Provider) Send(_ context.Context, r *gateway.OutgoingRequest) (*gateway.TransportResponse, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.sent = append(p.sent, r)
	for _, resp := range p.responses {
		if resp.pattern.MatchString(r.URL) {
			return &gateway.TransportResponse{Status: resp.status, Body: resp.body}, nil
		}
	}
	return nil, &gateway.TransportError{Message: "stray request to " + r.URL + " (no fixture answers it)"}
}

// Sent is every request sent, in order.
func (p *Provider) Sent() []*gateway.OutgoingRequest {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]*gateway.OutgoingRequest(nil), p.sent...)
}

// TestConfig is a test config for a built-in driver with placeholder credentials.
func TestConfig(driver string) *gateway.DriverConfig {
	config := gateway.NewDriverConfig(driver)
	keys := drivers.ConfigKeys(driver)
	for _, key := range keys.Secrets {
		value := "test-" + key
		switch {
		case driver == "paysky":
			value = "74657374"
		case driver == "fake" && key == "secret":
			value = fake.TestSecret
		case driver == "stripe" && key == "secret_key":
			value = "sk_test_egypay"
		case driver == "stripe" && key == "webhook_secret":
			value = "whsec_test_secret"
		}
		config.Credential(key, value)
	}
	if driver == "paypal" {
		config.Option("webhook_id", "1JE4291016473214C")
	}
	for _, key := range keys.Required {
		if _, ok := config.Get(key); ok {
			continue
		}
		if _, err := config.Secret(key); err == nil {
			continue
		}
		config.Option(key, "test-"+key)
	}
	return config
}

// TestEnv is the environment that configures driver like TestConfig(driver) plus options.
func TestEnv(driver string, options map[string]string) map[string]string {
	config := TestConfig(driver)
	keys := drivers.ConfigKeys(driver)
	prefix := "EGYPAY_" + gateway.EnvName(driver) + "_"
	env := map[string]string{}
	for _, key := range append(append([]string{}, keys.Secrets...), keys.Options...) {
		if v, err := config.Secret(key); err == nil {
			env[prefix+strings.ToUpper(key)] = v
		} else if v, ok := config.Get(key); ok {
			env[prefix+strings.ToUpper(key)] = v
		}
	}
	for key, value := range options {
		env[prefix+strings.ToUpper(key)] = value
	}
	return env
}

func jsonPost(payload any) *gateway.IncomingRequest {
	return gateway.PostRequest(gateway.MustJSON(payload)).WithHeader("content-type", "application/json")
}

// SignedWebhook signs payload (the provider's own webhook body, see the */webhook_paid.json
// fixtures) the way the config's driver signs webhooks (every built-in driver but PayPal, which
// signs with its own private key). XPay and Stripe webhooks are signed at the current time.
func SignedWebhook(config *gateway.DriverConfig, payload any) (*gateway.IncomingRequest, error) {
	switch config.Driver {
	case "fake":
		secret, err := config.Secret("secret")
		if err != nil {
			return nil, err
		}
		return fake.Webhook(secret, payload), nil
	case "paymob", "paymob_legacy":
		obj, ok := gateway.Pointer(payload, "/obj")
		if !ok {
			return nil, gateway.ErrInvalidRequest("a Paymob webhook needs `obj`")
		}
		secret, err := config.Secret("hmac_secret")
		if err != nil {
			return nil, err
		}
		hmac := signature.HMACSHA512Hex([]byte(secret), []byte(paymob.TransactionHMACString(obj)))
		return jsonPost(payload).WithQuery("hmac", hmac), nil
	case "fawry":
		secret, err := config.Secret("secure_key")
		if err != nil {
			return nil, err
		}
		body, ok := gateway.ToValue(payload).(map[string]any)
		if !ok {
			return nil, gateway.ErrInvalidRequest("a Fawry notification is an object")
		}
		body["messageSignature"] = signature.SHA256Hex([]byte(fawry.NotificationString(body) + secret))
		return jsonPost(body), nil
	case "kashier":
		data, ok := gateway.Pointer(payload, "/data")
		if !ok {
			return nil, gateway.ErrInvalidRequest("a Kashier webhook needs `data`")
		}
		secret, err := config.Secret("api_key")
		if err != nil {
			return nil, err
		}
		sig := signature.HMACSHA256Hex([]byte(secret), []byte(kashier.WebhookSignatureString(data)))
		return jsonPost(payload).WithHeader(kashier.SignatureHeader, sig), nil
	default:
		return signedWebhookMore(config, payload)
	}
}

// signedWebhookMore signs the webhooks of the drivers SignedWebhook does not sign itself.
func signedWebhookMore(config *gateway.DriverConfig, payload any) (*gateway.IncomingRequest, error) {
	secret := func(key string) (string, error) { return config.Secret(key) }
	switch config.Driver {
	case "geidea":
		body, ok := gateway.ToValue(payload).(map[string]any)
		if !ok || body["order"] == nil {
			return nil, gateway.ErrInvalidRequest("a Geidea callback needs `order`")
		}
		timestamp, _ := gateway.FirstText(body, "/timeStamp", "/timestamp")
		publicKey, err := config.Require("public_key")
		if err != nil {
			return nil, err
		}
		key, err := secret("api_password")
		if err != nil {
			return nil, err
		}
		body["signature"] = signature.HMACSHA256Base64([]byte(key), []byte(geidea.CallbackString(publicKey, body["order"], timestamp)))
		return jsonPost(body), nil
	case "paysky":
		object, _ := gateway.ToValue(payload).(map[string]any)
		fields := make([][2]string, 0, len(object))
		for key, value := range object {
			if key != "SecureHash" {
				fields = append(fields, [2]string{key, gateway.ValueText(value)})
			}
		}
		key, err := secret("secret_key")
		if err != nil {
			return nil, err
		}
		body, err := paysky.SignedNotification(key, fields)
		if err != nil {
			return nil, err
		}
		return jsonPost(body), nil
	case "opay":
		body, ok := gateway.ToValue(payload).(map[string]any)
		if !ok || body["payload"] == nil {
			return nil, gateway.ErrInvalidRequest("an OPay callback needs `payload`")
		}
		key, err := secret("secret_key")
		if err != nil {
			return nil, err
		}
		body["sha512"] = signature.HMACSHA3512Hex([]byte(key), []byte(opay.CallbackString(body["payload"])))
		return jsonPost(body), nil
	case "fawaterak":
		body, _ := gateway.ToValue(payload).(map[string]any)
		if body == nil {
			body = map[string]any{}
		}
		field := func(key string) string {
			if v, ok := body[key]; ok {
				return gateway.ValueText(v)
			}
			return ""
		}
		var message string
		if _, ok := body["invoice_id"]; ok {
			message = fawaterak.PaidHashString(field("invoice_id"), field("invoice_key"), field("payment_method"))
		} else {
			method := field("payment_method")
			if _, ok := body["paymentMethod"]; ok {
				method = field("paymentMethod")
			}
			message = fawaterak.ExpiryHashString(field("referenceId"), method)
		}
		key, err := secret("api_key")
		if err != nil {
			return nil, err
		}
		body["hashKey"] = signature.HMACSHA256Hex([]byte(key), []byte(message))
		return jsonPost(body), nil
	case "paytabs":
		key, err := secret("server_key")
		if err != nil {
			return nil, err
		}
		body := gateway.MustJSON(payload)
		return gateway.PostRequest(body).WithHeader("content-type", "application/json").
			WithHeader(paytabs.SignatureHeader, signature.HMACSHA256Hex([]byte(key), body)), nil
	case "xpay":
		// Signed now, so the driver's replay window accepts it.
		key, err := secret("webhook_secret")
		if err != nil {
			return nil, err
		}
		body := gateway.MustJSON(payload)
		header := xpay.SignatureHeaderFor(key, time.Now().Unix(), body)
		return gateway.PostRequest(body).WithHeader("content-type", "application/json").
			WithHeader(xpay.SignatureHeader, header), nil
	case "stripe":
		// Signed now, so the driver's replay window accepts it.
		key, err := secret("webhook_secret")
		if err != nil {
			return nil, err
		}
		key, _, _ = strings.Cut(key, ",")
		body := gateway.MustJSON(payload)
		header := stripe.SignatureHeaderValue(strings.TrimSpace(key), time.Now().Unix(), body)
		return gateway.PostRequest(body).WithHeader("content-type", "application/json").
			WithHeader(stripe.SignatureHeader, header), nil
	case "myfatoorah":
		codeValue, ok := gateway.Pointer(payload, "/Event/Code")
		code, isInt := int64(0), false
		if n, isNumber := codeValue.(json.Number); ok && isNumber {
			if v, err := n.Int64(); err == nil {
				code, isInt = v, true
			}
		}
		if !isInt {
			return nil, gateway.ErrInvalidRequest("a MyFatoorah webhook needs `Event.Code`")
		}
		data, ok := gateway.Pointer(payload, "/Data")
		if !ok {
			return nil, gateway.ErrInvalidRequest("a MyFatoorah webhook needs `Data`")
		}
		key, err := secret("webhook_secret")
		if err != nil {
			return nil, err
		}
		sig, ok := myfatoorah.WebhookSignature(key, code, data)
		if !ok {
			return nil, gateway.ErrInvalidRequest("no MyFatoorah event code %d", code)
		}
		return jsonPost(payload).WithHeader(myfatoorah.SignatureHeader, sig).WithHeader(myfatoorah.VersionHeader, "v2"), nil
	}
	return nil, gateway.ErrConfig("no webhook signing helper for driver `%s`", config.Driver)
}
