package egypay_test

import (
	"io/fs"
	"strings"
	"testing"
	"time"

	egypay "github.com/eng-abdelrahman-mostafa/egypay/go"
	"github.com/eng-abdelrahman-mostafa/egypay/go/egypaytest"
	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/conformance"
	"github.com/eng-abdelrahman-mostafa/egypay/go/internal/spec"
)

// rawFixture is a recorded fixture's text.
func rawFixture(t testing.TB, path string) string {
	t.Helper()
	data, err := fs.ReadFile(spec.Files, "fixtures/"+path)
	if err != nil {
		t.Fatalf("fixture %s: %v", path, err)
	}
	return string(data)
}

// providerWith answers driver's API with its fixtures, after the answers in first (they win),
// with edit applied to each fixture's text.
func providerWith(t testing.TB, driver string, first [][2]string, edit func(path, body string) string) *egypaytest.Provider {
	t.Helper()
	p := &egypaytest.Provider{}
	for _, answer := range first {
		p.Respond(answer[0], []byte(answer[1]))
	}
	for _, f := range egypaytest.Fixtures {
		if f[1] == "" || !strings.HasPrefix(f[0], driver+"/") {
			continue
		}
		body := rawFixture(t, f[0])
		if edit != nil {
			body = edit(f[0], body)
		}
		p.Respond(f[1], []byte(body))
	}
	return p
}

// pipelineHarnesses runs fn on every engine with driver configured from its test config plus
// options (and the fake driver as the default).
func pipelineHarnesses(t *testing.T, driver string, options map[string]string, fn func(t *testing.T, h *egypaytest.Harness)) {
	config := func() *egypay.Config { return egypaytest.Config(egypaytest.TestEnv(driver, options)) }
	egypaytest.Engines(t, config, fn)
}

// startPipeline checks out 10000 EGP on driver with reference pay_fixture.
func startPipeline(t *testing.T, h *egypaytest.Harness, driver string) string {
	t.Helper()
	request := gateway.NewCheckoutRequest(gateway.EGPMoney(10000))
	request.Reference = pipelineReference
	request.Customer = gateway.Customer{FirstName: "Test", LastName: "Customer", Email: "customer@example.com", Phone: "01234567891"}
	started := egypaytest.Must(h.Payments().Checkout(h.Context, driver, request)).In(t)
	if started.Payment.Status != gateway.StatusPending {
		t.Fatalf("checkout %s", started.Payment.Status)
	}
	return started.Payment.Reference
}

func signingConfig(driver string, options map[string]string) *gateway.DriverConfig {
	config := egypaytest.TestConfig(driver)
	for k, v := range options {
		config.Option(k, v)
	}
	return config
}

func expect2xx(t *testing.T, code int, body, what string) {
	t.Helper()
	if code < 200 || code > 299 {
		t.Fatalf("%s answered %d %s", what, code, body)
	}
}

// waitsForTheInquiry: the inquiry fixture is edited so the payment isn't paid; the signed paid
// webhook answers 2xx and the payment stays pending.
func waitsForTheInquiry(t *testing.T, driver, inquiry, from, to string) {
	pipelineHarnesses(t, driver, nil, func(t *testing.T, h *egypaytest.Harness) {
		h.Context = gateway.WithTransport(h.Context, providerWith(t, driver, nil, func(path, body string) string {
			if path != inquiry {
				return body
			}
			if !strings.Contains(body, from) {
				t.Fatalf("`%s` is not in %s", from, path)
			}
			return strings.ReplaceAll(body, from, to)
		}))
		reference := startPipeline(t, h, driver)
		webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig(driver), egypaytest.Fixture(driver+"/webhook_paid.json"))).In(t)
		code, body := postWebhook(h, driver, webhook)
		expect2xx(t, code, body, "webhook")
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("%s: a webhook alone settled the payment (%s)", driver, p.Status)
		}
	})
}

func TestScenarioPipeline005GeideaSettlesByInquiry(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-005")
	settles(t, "geidea", nil)
	waitsForTheInquiry(t, "geidea", "geidea/order.json", `"detailedStatus": "Paid"`, `"detailedStatus": "Pending"`)
}

func TestScenarioPipeline006PaySkySettlesByInquiry(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-006")
	settles(t, "paysky", map[string]string{"merchant_id": "45374", "terminal_id": "84949616"})
}

func TestScenarioPipeline007PaySkyWaitsForTheInquiry(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-007")
	options := map[string]string{"merchant_id": "45374", "terminal_id": "84949616"}
	pipelineHarnesses(t, "paysky", options, func(t *testing.T, h *egypaytest.Harness) {
		empty := `{"Success": true, "Message": "", "TotalCountAllTransaction": 0, "Transactions": []}`
		provider := (&egypaytest.Provider{}).Respond("*/FilterTransactions*", []byte(empty))
		h.Context = gateway.WithTransport(h.Context, provider)
		reference := startPipeline(t, h, "paysky")
		webhook := egypaytest.Must(egypaytest.SignedWebhook(signingConfig("paysky", options), egypaytest.Fixture("paysky/webhook_paid.json"))).In(t)
		code, body := postWebhook(h, "paysky", webhook)
		expect2xx(t, code, body, "webhook")
		if p := find(t, h, reference); p.Status != gateway.StatusPending {
			t.Fatalf("payment %s", p.Status)
		}
	})
}

func TestScenarioPipeline008OPaySettles(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-008")
	settles(t, "opay", nil)
}

func TestScenarioPipeline009FawaterakSettlesByInquiry(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-009")
	settles(t, "fawaterak", nil)
	waitsForTheInquiry(t, "fawaterak", "fawaterak/invoice_data.json", `"paid": 1`, `"paid": 0`)
}

func TestScenarioPipeline010PayTabsSettles(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-010")
	settles(t, "paytabs", map[string]string{"profile_id": "12345"})
}

func TestScenarioPipeline011XPaySettles(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-011")
	pipelineHarnesses(t, "xpay", nil, func(t *testing.T, h *egypaytest.Harness) {
		// XPay webhooks are signed now: the clock runs at the real time for the replay window.
		h.Clock.Set(time.Now())
		h.Context = gateway.WithTransport(h.Context, egypaytest.FakeProvider("xpay"))
		reference := startPipeline(t, h, "xpay")
		webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("xpay"), egypaytest.Fixture("xpay/webhook_paid.json"))).In(t)
		for attempt := range 2 {
			code, body := postWebhook(h, "xpay", webhook)
			expect2xx(t, code, body, "webhook")
			if p := find(t, h, reference); p.Status != gateway.StatusPaid {
				t.Fatalf("after webhook %d the payment is %s", attempt, p.Status)
			}
		}
	})
}

func TestScenarioPipeline012XPayReturnsAndRefundWebhooks(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-012")
	pipelineHarnesses(t, "xpay", nil, func(t *testing.T, h *egypaytest.Harness) {
		h.Clock.Set(time.Now())
		h.Context = gateway.WithTransport(h.Context, egypaytest.FakeProvider("xpay"))
		reference := startPipeline(t, h, "xpay")
		response := h.Get("/egypay/return/xpay?session_id=cs_test_a1b2c3d4e5f6")
		expectStatus(t, response.Code, 303, "return")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("after the return the payment is %s", p.Status)
		}
		refund := map[string]any{
			"id": "evt_test_refund_1", "object": "event", "api_version": "2026-12-10",
			"created": "2026-12-17T11:00:00.000Z", "type": "charge.refunded", "livemode": false,
			"data": map[string]any{"object": map[string]any{
				"id": "ch_test_1a2b3c4d", "object": "charge", "amount": 10000,
				"amountRefunded": 2500, "currency": "EGP", "refunded": false,
				"paymentIntentId": "pi_test_9f8e7d6c5b4a",
			}},
			"request": nil,
		}
		webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("xpay"), refund)).In(t)
		code, body := postWebhook(h, "xpay", webhook)
		expect2xx(t, code, body, "refund webhook")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("after the refund webhook the payment is %s", p.Status)
		}
	})
}

func TestScenarioPipeline013MyFatoorahSettlesByInquiry(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-013")
	settles(t, "myfatoorah", nil)
	waitsForTheInquiry(t, "myfatoorah", "myfatoorah/invoice.json", `"Status": "SUCCESS"`, `"Status": "INPROGRESS"`)
}

func TestScenarioPipeline014MyFatoorahReturnsAndRefundWebhooks(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-014")
	pipelineHarnesses(t, "myfatoorah", nil, func(t *testing.T, h *egypaytest.Harness) {
		h.Context = gateway.WithTransport(h.Context, egypaytest.FakeProvider("myfatoorah"))
		reference := startPipeline(t, h, "myfatoorah")
		response := h.Get("/egypay/return/myfatoorah?reference=pay_fixture&paymentId=07077323798392274173")
		expectStatus(t, response.Code, 303, "return")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("after the return the payment is %s", p.Status)
		}
		webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("myfatoorah"), egypaytest.Fixture("myfatoorah/webhook_refund.json"))).In(t)
		code, body := postWebhook(h, "myfatoorah", webhook)
		expect2xx(t, code, body, "refund webhook")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("after the refund webhook the payment is %s", p.Status)
		}
	})
}

func TestScenarioPipeline020SingleCallbackTellsMyFatoorahFromKashier(t *testing.T) {
	conformance.Scenario(t, "S-PIPE-020")
	env := mergeEnv(egypaytest.TestEnv("kashier", nil), egypaytest.TestEnv("myfatoorah", nil))
	env["EGYPAY_CALLBACK_GATEWAYS"] = "kashier,myfatoorah"
	egypaytest.Engines(t, egypaytest.ConfigWith(env), func(t *testing.T, h *egypaytest.Harness) {
		h.Context = gateway.WithTransport(h.Context, egypaytest.FakeProvider("myfatoorah"))
		reference := startPipeline(t, h, "myfatoorah")
		payload := egypaytest.Fixture("myfatoorah/webhook_paid.json")
		webhook := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("myfatoorah"), payload)).In(t)
		response := h.Payments().HandleAnyWebhook(h.Context, webhook)
		expectStatus(t, response.Status, 200, "shared callback")
		if p := find(t, h, reference); p.Status != gateway.StatusPaid {
			t.Fatalf("payment %s", p.Status)
		}
		forged := egypaytest.Must(egypaytest.SignedWebhook(egypaytest.TestConfig("myfatoorah").Credential("webhook_secret", "not-the-secret"), payload)).In(t)
		expectStatus(t, h.Payments().HandleAnyWebhook(h.Context, forged).Status, 401, "forged")
	})
}
