package egypay_test

import (
	"encoding/json"
	"io/fs"
	"strings"
	"sync"
	"testing"
	"time"

	"go.laravel.com/db"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/paypal"
	"github.com/eng-abdelrahman-mostafa/egypay/go/drivers/stripe"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/spec"
	"github.com/eng-abdelrahman-mostafa/egypay/go/store"
)

// paypalTestReference is the payment the recorded PayPal fixtures belong to (order
// 5O190127TN364715T, capture 2GG279541U471931P).
const paypalTestReference = "pay_ABCDEFGHJKMNPQRSTVWXYZ23"

// paypalCertURL is the certificate URL the recorded PayPal deliveries name.
const paypalCertURL = "https://api.sandbox.paypal.com/v1/notifications/certs/CERT-egypay-test"

const worldRule = `{"version":"1","rules":[{"id":"world","kind":"route",
    "when":{"all":[{"attr":"customer.country","op":"exists"}]},
    "then":{"gateways":[{"gateway":"%s"}],"country_sensitive":true}}]}`

func internationalArea(driver string, extra map[string]string) func() *egypay.Config {
	return func() *egypay.Config {
		env := egypaytest.TestEnv(driver, nil)
		env["EGYPAY_DRIVERS"] = driver
		for k, v := range extra {
			env[k] = v
		}
		return egypaytest.Config(env)
	}
}

// stripeProvider answers Stripe from its fixtures and sets the test clock to now: the signed
// webhook helper signs at the current time, inside Stripe's replay window.
func stripeProvider(h *egypaytest.Harness) *egypaytest.Provider {
	h.Clock.Set(time.Now())
	http := egypaytest.FakeProvider("stripe")
	h.Context = gateway.WithTransport(h.Context, http)
	return http
}

func outgoingHeader(r *gateway.OutgoingRequest, name string) string {
	for _, h := range r.Headers {
		if strings.EqualFold(h.Name, name) {
			return h.Value
		}
	}
	return ""
}

func sentTo(p *egypaytest.Provider, suffix string) []*gateway.OutgoingRequest {
	var out []*gateway.OutgoingRequest
	for _, r := range p.Sent() {
		if strings.HasSuffix(r.URL, suffix) {
			out = append(out, r)
		}
	}
	return out
}

func usdRequest(minor int64, reference string) *gateway.CheckoutRequest {
	request := gateway.NewCheckoutRequest(usd(minor))
	if reference != "" {
		request.Reference = reference
	}
	request.ReturnURL = gateway.Ptr("https://shop.example/return")
	return request
}

func countryRequest(minor int64, country, key string) *gateway.CheckoutRequest {
	request := usdRequest(minor, "")
	request.IdempotencyKey = &key
	request.Customer.Country = &country
	return request
}

// deliverConcurrently delivers request raceTasks times at once; every delivery must answer 200.
func deliverConcurrently(t *testing.T, h *egypaytest.Harness, driver string, request *gateway.IncomingRequest) {
	t.Helper()
	statuses := make([]int, raceTasks)
	parallel(raceTasks, func(i int) {
		statuses[i] = h.Payments().HandleWebhook(h.Context, driver, request).Status
	})
	for _, status := range statuses {
		if status != 200 {
			t.Fatalf("%s: statuses %v", driver, statuses)
		}
	}
}

func reviewRows(t *testing.T, h *egypaytest.Harness, id int64) int {
	t.Helper()
	n, err := db.Table(store.Outbox).WhereEq("payment_transaction_id", id).WhereEq("kind", "needs_review").Count(h.DBContext())
	if err != nil {
		t.Fatal(err)
	}
	return n
}

func TestScenarioInternational001StripeParallelWebhooks(t *testing.T) {
	conformance.Scenario(t, "S-INTL-001")
	egypaytest.Engines(t, internationalArea("stripe", nil), func(t *testing.T, h *egypaytest.Harness) {
		http := stripeProvider(h)
		payments := h.Payments()
		started := egypaytest.Must(payments.Checkout(h.Context, "stripe", usdRequest(2073, "pay_fixture"))).In(t)
		if link, _ := started.Checkout.Link(); link != "https://checkout.stripe.com/c/pay/cs_test_fixture" {
			t.Fatalf("link %q", link)
		}
		create := http.Sent()[0]
		if outgoingHeader(create, "Stripe-Version") != "2026-12-16.endive" ||
			outgoingHeader(create, "Idempotency-Key") != "egypay:pay_fixture:checkout" {
			t.Fatalf("create headers %+v", create.Headers)
		}

		config := egypaytest.TestConfig("stripe")
		paid := egypaytest.Fixture("stripe/webhook_paid.json")
		request := egypaytest.Must(egypaytest.SignedWebhook(config, paid)).In(t)
		raceWebhooks(t, h, "stripe", request, "pay_fixture")
		paidOnce(t, h, "pay_fixture")
		if status := payments.HandleWebhook(h.Context, "stripe", request).Status; status != 200 {
			t.Fatalf("redelivery answered %d", status)
		}
		payment := paidOnce(t, h, "pay_fixture")
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		if payment.Amount != usd(2073) {
			t.Fatalf("amount %s", payment.Amount)
		}

		// A dispute, delivered many times at once: one event.
		dispute := egypaytest.Must(egypaytest.SignedWebhook(config, egypaytest.Fixture("stripe/webhook_dispute.json"))).In(t)
		deliverConcurrently(t, h, "stripe", dispute)
		if n := egypaytest.Count[egypay.PaymentDisputed](h.Events); n != 1 {
			t.Fatalf("PaymentDisputed %d", n)
		}

		// A forged delivery is refused before anything is looked up.
		forged := gateway.PostRequest(gateway.MustJSON(paid)).
			WithHeader(stripe.SignatureHeader, stripe.SignatureHeaderValue("whsec_other", 1, []byte("{}")))
		if status := payments.HandleWebhook(h.Context, "stripe", forged).Status; status != 401 {
			t.Fatalf("forged delivery answered %d", status)
		}

		refundRequest := gateway.NewRefundRequest(usd(500))
		refundRequest.RefundReference = "rf_stripe"
		refund := egypaytest.Must(payments.Refund(h.Context, "pay_fixture", refundRequest)).In(t)
		if refund.Status != "succeeded" {
			t.Fatalf("refund %s", refund.Status)
		}
		calls := sentTo(http, "/v1/refunds")
		if len(calls) != 1 || outgoingHeader(calls[0], "Idempotency-Key") != "egypay:rf_stripe:refund" {
			t.Fatalf("refund calls %d", len(calls))
		}

		// Stripe's own refund event, delivered many times at once, counts nothing twice.
		refunded := map[string]any{
			"id": "evt_test_fixture_refunded", "object": "event",
			"api_version": "2026-12-16.endive", "type": "charge.refunded",
			"data": map[string]any{"object": map[string]any{
				"id": "ch_test_fixture", "object": "charge", "amount": 2073,
				"amount_refunded": 500, "currency": "usd", "payment_intent": "pi_test_fixture",
				"metadata": map[string]any{"egypay_reference": "pay_fixture"},
			}},
		}
		raceWebhooks(t, h, "stripe", egypaytest.Must(egypaytest.SignedWebhook(config, refunded)).In(t), "pay_fixture")
		payment = find(t, h, "pay_fixture")
		if payment.Status != gateway.StatusPartiallyRefunded || payment.Refunded != usd(500) {
			t.Fatalf("after the refund event: %s, refunded %s", payment.Status, payment.Refunded)
		}
	})
}

func TestScenarioInternational002StripeCardSavedFromTheWebhook(t *testing.T) {
	conformance.Scenario(t, "S-INTL-002")
	egypaytest.Engines(t, internationalArea("stripe", nil), func(t *testing.T, h *egypaytest.Harness) {
		withAppKey(t, h)
		http := stripeProvider(h)
		payments := h.Payments()
		customer := gateway.Customer{ID: gateway.Ptr("cust-1"), FirstName: "Test", LastName: "Customer", Email: "c@example.com", Phone: "0123"}
		request := usdRequest(2073, "pay_fixture")
		request.Customer = customer
		request.Options["save_card"] = true
		egypaytest.Must(payments.Checkout(h.Context, "stripe", request)).In(t)
		form := string(http.Sent()[0].Body)
		if !strings.Contains(form, "customer_creation=always") ||
			!strings.Contains(form, "payment_intent_data%5Bsetup_future_usage%5D=off_session") {
			t.Fatalf("create form %s", form)
		}

		// Only the signed webhook arrives: the card comes from the inquiry it triggers.
		config := egypaytest.TestConfig("stripe")
		webhook := egypaytest.Must(egypaytest.SignedWebhook(config, egypaytest.Fixture("stripe/webhook_paid.json"))).In(t)
		if status := payments.HandleWebhook(h.Context, "stripe", webhook).Status; status != 200 {
			t.Fatalf("webhook answered %d", status)
		}
		payment := paidOnce(t, h, "pay_fixture")
		var inquiry *gateway.OutgoingRequest
		for _, r := range http.Sent() {
			if r.Method == "GET" {
				inquiry = r
				break
			}
		}
		if inquiry == nil {
			t.Fatal("no inquiry")
		}
		for _, expand := range []string{
			"expand%5B%5D=payment_intent&",
			"expand%5B%5D=payment_intent.latest_charge.balance_transaction",
			"expand%5B%5D=payment_intent.payment_method",
		} {
			if !strings.Contains(inquiry.URL+"&", expand) {
				t.Fatalf("inquiry %s lacks %s", inquiry.URL, expand)
			}
		}
		if payment.PayerCountry == nil || *payment.PayerCountry != "DE" || payment.Settled == nil || *payment.Settled != usd(1983) {
			t.Fatalf("payer country %v settled %v", payment.PayerCountry, payment.Settled)
		}
		cards := egypaytest.Must(payments.SavedCards(h.Context, "cust-1")).In(t)
		if len(cards) != 1 || cards[0].ProviderCustomer == nil || *cards[0].ProviderCustomer != "cus_test_fixture" ||
			cards[0].LastFour == nil || *cards[0].LastFour != "4242" {
			t.Fatalf("cards %+v", cards)
		}

		charge := usdRequest(2073, "pay_charge")
		charge.Customer = customer
		charged := egypaytest.Must(payments.ChargeSavedCard(h.Context, cards[0].ID, charge)).In(t)
		if charged.Payment.Status != gateway.StatusPaid {
			t.Fatalf("charged %s", charged.Payment.Status)
		}
		calls := sentTo(http, "/v1/payment_intents")
		if len(calls) != 1 {
			t.Fatalf("%d off-session charges", len(calls))
		}
		form = string(calls[0].Body)
		for _, field := range []string{"customer=cus_test_fixture", "payment_method=pm_test_fixture", "off_session=true", "confirm=true"} {
			if !strings.Contains(form, field) {
				t.Fatalf("charge form %s lacks %s", form, field)
			}
		}
		if key := outgoingHeader(calls[0], "Idempotency-Key"); key != "egypay:pay_charge:charge" {
			t.Fatalf("idempotency key %q", key)
		}
	})
}

func TestScenarioInternational003StripeCardFromAnotherCountry(t *testing.T) {
	conformance.Scenario(t, "S-INTL-003")
	rules := strings.Replace(worldRule, "%s", "stripe", 1)
	egypaytest.Engines(t, internationalArea("stripe", map[string]string{"EGYPAY_ROUTING_RULES": rules}), func(t *testing.T, h *egypaytest.Harness) {
		stripeProvider(h)
		started := egypaytest.Must(h.Payments().CheckoutRouted(h.Context, countryRequest(2073, "FR", "order-fr"), nil)).In(t)
		reference := started.Payment.Reference
		if started.Payment.RoutingRule == nil || *started.Payment.RoutingRule != "world" {
			t.Fatalf("routing rule %v", started.Payment.RoutingRule)
		}
		var paid any
		if err := json.Unmarshal([]byte(strings.ReplaceAll(rawFixture(t, "stripe/webhook_paid.json"), "pay_fixture", reference)), &paid); err != nil {
			t.Fatal(err)
		}
		request := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("stripe"), paid)).In(t)
		// One delivery first, so the webhook (not a racing inquiry) settles it.
		if status := h.Payments().HandleWebhook(h.Context, "stripe", request).Status; status != 200 {
			t.Fatalf("webhook answered %d", status)
		}
		raceWebhooks(t, h, "stripe", request, reference)
		payment := paidOnce(t, h, reference)
		if payment.PayerCountry == nil || *payment.PayerCountry != "DE" || !payment.NeedsReview {
			t.Fatalf("payer country %v, needs_review %v", payment.PayerCountry, payment.NeedsReview)
		}
		if n := reviewRows(t, h, payment.ID); n != 1 {
			t.Fatalf("%d needs_review rows", n)
		}
	})
}

// paypalDelivery is a recorded, signed PayPal webhook delivery.
func paypalDelivery(t *testing.T, name string) *gateway.IncomingRequest {
	t.Helper()
	var file struct {
		Deliveries map[string]struct {
			Body    string            `json:"body"`
			Headers map[string]string `json:"headers"`
		} `json:"deliveries"`
	}
	if err := json.Unmarshal([]byte(rawFixture(t, "paypal/deliveries.json")), &file); err != nil {
		t.Fatal(err)
	}
	delivery, ok := file.Deliveries[name]
	if !ok {
		t.Fatalf("no PayPal delivery %s", name)
	}
	request := gateway.PostRequest([]byte(delivery.Body)).WithHeader("content-type", "application/json")
	for header, value := range delivery.Headers {
		request = request.WithHeader(header, value)
	}
	return request
}

// paypalArea is the PayPal area setup: the key store serves the test certificate.
func paypalHarnesses(t *testing.T, extra map[string]string, fn func(t *testing.T, h *egypaytest.Harness, http *egypaytest.Provider)) {
	egypaytest.Engines(t, internationalArea("paypal", extra), func(t *testing.T, h *egypaytest.Harness) {
		cert, err := fs.ReadFile(spec.Files, "fixtures/paypal/test-cert.pem")
		if err != nil {
			t.Fatal(err)
		}
		h.Egypay.SetKeyStore(gateway.StaticKeyStore{paypalCertURL: cert})
		http := egypaytest.FakeProvider("paypal")
		h.Context = gateway.WithTransport(h.Context, http)
		fn(t, h, http)
	})
}

func startPayPal(t *testing.T, h *egypaytest.Harness) {
	t.Helper()
	started := egypaytest.Must(h.Payments().Checkout(h.Context, "paypal", usdRequest(2073, paypalTestReference))).In(t)
	if link, _ := started.Checkout.Link(); link != "https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T" {
		t.Fatalf("link %q", link)
	}
}

var paypalTolerance = map[string]string{"EGYPAY_PAYPAL_WEBHOOK_TOLERANCE": "0"}

func TestScenarioInternational004PayPalParallelWebhooks(t *testing.T) {
	conformance.Scenario(t, "S-INTL-004")
	paypalHarnesses(t, paypalTolerance, func(t *testing.T, h *egypaytest.Harness, _ *egypaytest.Provider) {
		startPayPal(t, h)
		request := paypalDelivery(t, "capture_completed")
		raceWebhooks(t, h, "paypal", request, paypalTestReference)
		paidOnce(t, h, paypalTestReference)
		if status := h.Payments().HandleWebhook(h.Context, "paypal", request).Status; status != 200 {
			t.Fatalf("redelivery answered %d", status)
		}
		paidOnce(t, h, paypalTestReference)
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}

		// One changed byte and the signature no longer holds.
		body := append([]byte(nil), request.Body...)
		body[len(body)-10] ^= 1
		forged := gateway.PostRequest(body)
		for _, name := range paypal.Headers {
			value, _ := request.Header(name)
			forged = forged.WithHeader(name, value)
		}
		if status := h.Payments().HandleWebhook(h.Context, "paypal", forged).Status; status != 401 {
			t.Fatalf("forged delivery answered %d", status)
		}
	})
}

func TestScenarioInternational005PayPalApprovedOrderCapturedOnce(t *testing.T) {
	conformance.Scenario(t, "S-INTL-005")
	paypalHarnesses(t, paypalTolerance, func(t *testing.T, h *egypaytest.Harness, http *egypaytest.Provider) {
		startPayPal(t, h)
		// The return, the approval webhook and reconciliation all reach the order at once.
		parallel(raceTasks, func(int) { _, _ = h.Payments().Sync(h.Context, paypalTestReference) })
		paidOnce(t, h, paypalTestReference)
		captures := sentTo(http, "/capture")
		if len(captures) != 1 {
			t.Fatalf("%d capture calls", len(captures))
		}
		if id := outgoingHeader(captures[0], "PayPal-Request-Id"); id != "egypay:"+paypalTestReference+":complete" {
			t.Fatalf("PayPal-Request-Id %q", id)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
		payment := find(t, h, paypalTestReference)
		if payment.PayerCountry == nil || *payment.PayerCountry != "DE" || payment.Settled == nil || *payment.Settled != usd(1970) ||
			payment.TransactionID == nil || *payment.TransactionID != "2GG279541U471931P" {
			t.Fatalf("payer %v settled %v transaction %v", payment.PayerCountry, payment.Settled, payment.TransactionID)
		}

		// From now on PayPal reports the captured order.
		captured := rawFixture(t, "paypal/order_capture.json")
		after := providerWith(t, "paypal", [][2]string{
			{"*/v2/checkout/orders/*/capture", captured},
			{"*/v2/checkout/orders/*", captured},
		}, nil)
		h.Context = gateway.WithTransport(h.Context, after)
		refundRequest := gateway.NewRefundRequest(usd(500))
		refundRequest.RefundReference = "rf_paypal"
		refund := egypaytest.Must(h.Payments().Refund(h.Context, paypalTestReference, refundRequest)).In(t)
		if refund.Status != "succeeded" {
			t.Fatalf("refund %s", refund.Status)
		}
		calls := sentTo(after, "/v2/payments/captures/2GG279541U471931P/refund")
		if len(calls) != 1 || outgoingHeader(calls[0], "PayPal-Request-Id") != "egypay:rf_paypal:refund" {
			t.Fatalf("refund calls %d", len(calls))
		}

		// PayPal's own refund event, many times at once: the total stays 5.00.
		raceWebhooks(t, h, "paypal", paypalDelivery(t, "capture_refunded"), paypalTestReference)
		payment = find(t, h, paypalTestReference)
		if payment.Status != gateway.StatusPartiallyRefunded || payment.Refunded != usd(500) {
			t.Fatalf("after the refund event: %s, refunded %s", payment.Status, payment.Refunded)
		}

		// A reversal is a dispute: one event, however often it arrives.
		deliverConcurrently(t, h, "paypal", paypalDelivery(t, "capture_reversed"))
		if n := egypaytest.Count[egypay.PaymentDisputed](h.Events); n != 1 {
			t.Fatalf("PaymentDisputed %d", n)
		}
		// One token for everything.
		if n := len(sentTo(http, "/v1/oauth2/token")) + len(sentTo(after, "/v1/oauth2/token")); n > 1 {
			t.Fatalf("%d token requests", n)
		}
	})
}

func TestScenarioInternational006PayPalParallelApprovalsCaptureOnce(t *testing.T) {
	conformance.Scenario(t, "S-INTL-006")
	paypalHarnesses(t, paypalTolerance, func(t *testing.T, h *egypaytest.Harness, http *egypaytest.Provider) {
		startPayPal(t, h)
		raceWebhooks(t, h, "paypal", paypalDelivery(t, "order_approved"), paypalTestReference)
		paidOnce(t, h, paypalTestReference)
		if n := len(sentTo(http, "/capture")); n != 1 {
			t.Fatalf("%d capture calls", n)
		}
		if n := egypaytest.Count[egypay.PaymentSucceeded](h.Events); n != 1 {
			t.Fatalf("PaymentSucceeded %d", n)
		}
	})
}

func TestScenarioInternational007PayPalPayerFromAnotherCountry(t *testing.T) {
	conformance.Scenario(t, "S-INTL-007")
	rules := strings.Replace(worldRule, "%s", "paypal", 1)
	paypalHarnesses(t, map[string]string{"EGYPAY_ROUTING_RULES": rules}, func(t *testing.T, h *egypaytest.Harness, http *egypaytest.Provider) {
		started := egypaytest.Must(h.Payments().CheckoutRouted(h.Context, countryRequest(2073, "FR", "order-fr"), nil)).In(t)
		reference := started.Payment.Reference
		var mu sync.Mutex
		var failures []error
		parallel(raceTasks, func(int) {
			if _, err := h.Payments().Sync(h.Context, reference); err != nil {
				mu.Lock()
				failures = append(failures, err)
				mu.Unlock()
			}
		})
		if len(failures) > 0 {
			t.Fatalf("%d inquiries failed: %v", len(failures), failures[0])
		}
		payment := paidOnce(t, h, reference)
		if n := len(sentTo(http, "/capture")); n != 1 {
			t.Fatalf("%d capture calls", n)
		}
		if payment.PayerCountry == nil || *payment.PayerCountry != "DE" || !payment.NeedsReview {
			t.Fatalf("payer country %v, needs_review %v", payment.PayerCountry, payment.NeedsReview)
		}
		if n := reviewRows(t, h, payment.ID); n != 1 {
			t.Fatalf("%d needs_review rows", n)
		}
	})
}
